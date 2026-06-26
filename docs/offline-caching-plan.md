# Offline Caching Plan: Cloud Media Providers (Navidrome & Jellyfin)

> **Codebase**: PixelPlayer (Android, Kotlin, Jetpack Compose, Hilt, Room, Media3 ExoPlayer)
> **Date**: 2026-06-26
> **Scope**: Download songs from Navidrome (Subsonic API) and Jellyfin for offline playback

---

## Table of Contents

1. [Problem Statement](#1-problem-statement)
2. [Design Goals & Constraints](#2-design-goals--constraints)
3. [Architecture Overview](#3-architecture-overview)
4. [Data Layer](#4-data-layer)
5. [Download Engine](#5-download-engine)
6. [Storage Manager](#6-storage-manager)
7. [Offline Playback Integration](#7-offline-playback-integration)
8. [User Preferences](#8-user-preferences)
9. [UI Layer](#9-ui-layer)
10. [Background Workers](#10-background-workers)
11. [Migration & DB Schema Changes](#11-migration--db-schema-changes)
12. [DI Registration](#12-di-registration)
13. [Implementation Phases](#13-implementation-phases)
14. [Edge Cases & Error Handling](#14-edge-cases--error-handling)
15. [Testing Strategy](#15-testing-strategy)

---

## 1. Problem Statement

PixelPlayer currently streams audio from Navidrome and Jellyfin in real time via local HTTP proxies (`CloudStreamProxy`). This requires a continuous network connection. There is **no mechanism** to persist audio files locally for offline playback — unlike Telegram (which has an LRU playback buffer via `TelegramCacheManager`) and Wear OS (which has a full download/transfer system with `LocalSongEntity`).

**What needs to be built**:

- A user-initiated download system for individual songs, albums, artists, and playlists from Navidrome and Jellyfin
- Persistent local storage of audio files with metadata tracking
- Offline detection and seamless playback fallback
- Storage quota management and cache eviction
- Background download worker with progress reporting
- UI for managing downloads (view, pause, resume, delete)

**What is NOT in scope**:

- Transcoded downloads: Currently we only need to implement downloading of exact files.
- Proactive/prefetch caching (may be a future enhancement)
- Streaming cache (the `CloudStreamProxy` URL cache is separate — it caches resolved stream URLs, not audio data)
- Downloads from other cloud providers (Netease, QQ Music, GDrive, Telegram) — these can follow the same pattern later

---

## 2. Design Goals & Constraints

### Goals

| Goal                                                                                | Priority |
| ----------------------------------------------------------------------------------- | -------- |
| **Reliable offline playback** — cached songs play without any network               | P0       |
| **User-control** — explicit download (not automatic prefetch)                       | P0       |
| **Batch operations** — download entire albums, playlists                            | P0       |
| **Album artwork caching** — download artwork alongside audio                        | P0       |
| **Background downloads** — survives app kill, uses WorkManager                      | P0       |
| **Storage awareness** — user-configurable quota, visible usage                      | P1       |
| **Resumable downloads** — support `Range` headers for interruption recovery         | P1       |
| **Per-provider management** — view/manage Navidrome & Jellyfin downloads separately | P2       |
| **Smart eviction** — LRU eviction when storage quota is exceeded                    | P2       |

### Constraints

- **No new third-party download libraries** — the codebase uses OkHttp + coroutines; the download engine must use these same primitives
- **Storage scope** — Use `Context.getExternalFilesDir()` (app-specific external storage) to avoid MANAGE_EXTERNAL_STORAGE permission. No MediaStore insertion for cached files.
- **File naming** — Files must be uniquely identifiable and traceable back to their source provider and song ID
- **Offline detection** — Must handle graceful degradation when playing cached content without network
- **Existing patterns** — Follow established patterns from `TelegramCacheManager` (LRU), `AlbumArtCacheManager` (size-limited cache), `WearMusicDatabase` (local song entity), and `SyncWorker`/`NavidromeSyncWorker` (WorkManager tasks)

---

## 3. Architecture Overview

```
┌─────────────────────────────────────────────────────────────────┐
│                         UI Layer                                 │
│  ┌──────────────────────┐  ┌──────────────────────────────────┐ │
│  │ DownloadViewModel     │  │  PlayerViewModel (extended)      │ │
│  │ - download queue      │  │  - offline detection             │ │
│  │ - storage stats       │  │  - cached vs streaming routing   │ │
│  │ - batch operations    │  │  - fallback logic                │ │
│  └──────────┬───────────┘  └──────────┬───────────────────────┘ │
└─────────────┼──────────────────────────┼────────────────────────┘
              │                          │
┌─────────────┼──────────────────────────┼────────────────────────┐
│             ▼                          ▼                        │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │                 DownloadManager (Facade)                   │  │
│  │  - orchestrates downloads, manages queue                  │  │
│  │  - coordinates with OfflineCacheRepository                │  │
│  │  - enforces storage quotas                                │  │
│  └───────────────────────────────────────────────────────────┘  │
│                         │                                        │
│          ┌──────────────┼──────────────┐                        │
│          ▼              ▼              ▼                        │
│  ┌────────────┐ ┌──────────────┐ ┌──────────────┐              │
│  │DownloadEngine│ │OfflineCache │ │StorageManager│              │
│  │(OkHttp)     │ │Repository    │ │(file I/O)    │              │
│  │- Range req  │ │(Room DAO)    │ │- path mgmt   │              │
│  │- chunked    │ │- CRUD        │ │- quota       │              │
│  │- resume     │ │- queries     │ │- eviction    │              │
│  └────────────┘ └──────────────┘ └──────────────┘              │
│                         │                                        │
│          ┌──────────────┴──────────────┐                        │
│          ▼                             ▼                        │
│  ┌──────────────┐            ┌──────────────────┐               │
│  │ DownloadWorker│           │ CloudStreamProxy  │               │
│  │(WorkManager)  │           │ (extended: serve  │               │
│  │- progress     │           │  cached files)    │               │
│  │- constraints  │           └──────────────────┘               │
│  └──────────────┘                                              │
└─────────────────────────────────────────────────────────────────┘
```

### Key Design Decisions

1. **Centralized `OfflineCacheManager`** — A new `@Singleton` that owns the download queue, coordinates file I/O, and enforces quotas. Mirrors `TelegramCacheManager`'s role but for persistent downloads.

2. **Dedicated Room entity `CachedSongEntity`** — Tracks what's downloaded, where it's stored, source provider, file size, download date, last access time (for LRU eviction). Separate from `SongEntity` to keep concerns clean.

3. **Stream proxy extension** — `CloudStreamProxy` subclasses (`NavidromeStreamProxy`, `JellyfinStreamProxy`) are extended to check `OfflineCacheManager` first and serve cached files directly, bypassing the network. This requires zero changes to ExoPlayer or the playback pipeline.

4. **WorkManager for all downloads** — Even single-song downloads go through `DownloadWorker` to ensure reliability across process death. Batch operations decompose into individual work requests with a unique tag per song.

5. **No automatic prefetch** — Downloads are always user-initiated. This keeps the feature predictable and respects user storage.

---

## 4. Data Layer

### 4.1 Room Entity: `CachedSongEntity`

```kotlin
// File: app/src/main/java/.../data/database/CachedSongEntity.kt

@Entity(
    tableName = "cached_songs",
    indices = [
        Index(value = ["source_type", "provider_song_id"], unique = true),
        Index(value = ["source_type"]),
        Index(value = ["download_status"]),
        Index(value = ["last_accessed"], unique = false)
    ]
)
data class CachedSongEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,

    // Provider identification
    @ColumnInfo(name = "source_type") val sourceType: Int,       // SourceType.NAVIDROME or SourceType.JELLYFIN
    @ColumnInfo(name = "provider_song_id") val providerSongId: String,  // Original ID from provider (e.g., Navidrome song ID)

    // Song metadata (denormalized for quick display without joins)
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_name") val albumName: String,
    @ColumnInfo(name = "album_id") val albumId: Long,           // Unified album ID
    @ColumnInfo(name = "duration") val duration: Long,
    @ColumnInfo(name = "mime_type") val mimeType: String?,
    @ColumnInfo(name = "bitrate") val bitrate: Int? = null,

    // File storage
    @ColumnInfo(name = "file_path") val filePath: String,       // Absolute path to cached audio file
    @ColumnInfo(name = "file_size") val fileSize: Long,         // Size in bytes
    @ColumnInfo(name = "artwork_path") val artworkPath: String? = null, // Local path to cached artwork

    // Download state
    @ColumnInfo(name = "download_status") val downloadStatus: DownloadStatus,
    @ColumnInfo(name = "downloaded_bytes") val downloadedBytes: Long = 0,  // For resume support
    @ColumnInfo(name = "downloaded_at") val downloadedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "last_accessed") val lastAccessed: Long = System.currentTimeMillis(),

    // Source reference (for re-download if needed)
    @ColumnInfo(name = "content_uri_string") val contentUriString: String,  // e.g., navidrome://songId
)

enum class DownloadStatus {
    PENDING,       // Queued, not yet started
    DOWNLOADING,   // In progress
    COMPLETED,     // Fully downloaded and verified
    FAILED,        // Download failed (with retry count)
    CANCELLED      // Cancelled by user
}
```

### 4.2 Room DAO: `OfflineCacheDao`

```kotlin
// File: app/src/main/java/.../data/database/OfflineCacheDao.kt

@Dao
interface OfflineCacheDao {
    // Query
    @Query("SELECT * FROM cached_songs WHERE download_status = :status")
    fun getSongsByStatus(status: DownloadStatus): Flow<List<CachedSongEntity>>

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED'")
    fun getDownloadedSongs(): Flow<List<CachedSongEntity>>

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED'")
    suspend fun getDownloadedSongsOnce(): List<CachedSongEntity>

    @Query("SELECT * FROM cached_songs WHERE source_type = :sourceType AND download_status = 'COMPLETED'")
    suspend fun getDownloadedSongsBySource(sourceType: Int): List<CachedSongEntity>

    @Query("SELECT * FROM cached_songs WHERE source_type = :sourceType AND provider_song_id = :songId")
    suspend fun getCachedSong(sourceType: Int, songId: String): CachedSongEntity?

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED' AND source_type = :sourceType AND provider_song_id IN (:songIds)")
    suspend fun getCachedSongsBatch(sourceType: Int, songIds: List<String>): List<CachedSongEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM cached_songs WHERE source_type = :sourceType AND provider_song_id = :songId AND download_status = 'COMPLETED')")
    suspend fun isSongCached(sourceType: Int, songId: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM cached_songs WHERE file_path = :filePath)")
    suspend fun isFileCached(filePath: String): Boolean

    @Query("SELECT SUM(file_size) FROM cached_songs WHERE download_status = 'COMPLETED'")
    suspend fun getTotalCachedSize(): Long?

    @Query("SELECT SUM(file_size) FROM cached_songs WHERE source_type = :sourceType AND download_status = 'COMPLETED'")
    suspend fun getCachedSizeBySource(sourceType: Int): Long?

    @Query("SELECT COUNT(*) FROM cached_songs WHERE download_status = 'COMPLETED'")
    suspend fun getCachedSongCount(): Int

    // Write
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(cachedSong: CachedSongEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(songs: List<CachedSongEntity>)

    @Query("UPDATE cached_songs SET download_status = :status, downloaded_bytes = :bytes WHERE id = :id")
    suspend fun updateProgress(id: Long, status: DownloadStatus, bytes: Long)

    @Query("UPDATE cached_songs SET download_status = :status, file_path = :filePath, file_size = :fileSize, downloaded_at = :downloadedAt WHERE id = :id")
    suspend fun markCompleted(id: Long, status: DownloadStatus, filePath: String, fileSize: Long, downloadedAt: Long)

    @Query("UPDATE cached_songs SET download_status = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, status: DownloadStatus)

    @Query("UPDATE cached_songs SET last_accessed = :timestamp WHERE id = :id")
    suspend fun touchLastAccessed(id: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE cached_songs SET artwork_path = :artworkPath WHERE id = :id")
    suspend fun updateArtworkPath(id: Long, artworkPath: String?)

    // Delete
    @Query("DELETE FROM cached_songs WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM cached_songs WHERE source_type = :sourceType")
    suspend fun deleteBySource(sourceType: Int)

    @Query("DELETE FROM cached_songs WHERE download_status = 'FAILED' OR download_status = 'CANCELLED'")
    suspend fun deleteStaleEntries()

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED' ORDER BY last_accessed ASC")
    suspend fun getSongsForEviction(): List<CachedSongEntity>  // Oldest first for LRU

    // Aggregation
    @Query("""
        SELECT album_id, album_name, artist_name,
               COUNT(*) as song_count,
               SUM(file_size) as total_size
        FROM cached_songs
        WHERE download_status = 'COMPLETED'
        GROUP BY album_id
        ORDER BY album_name
    """)
    fun getDownloadedAlbums(): Flow<List<DownloadedAlbumInfo>>

    @Query("SELECT * FROM cached_songs WHERE download_status IN ('PENDING', 'DOWNLOADING')")
    suspend fun getInProgressDownloads(): List<CachedSongEntity>

    @Query("SELECT COUNT(*) FROM cached_songs WHERE download_status IN ('PENDING', 'DOWNLOADING')")
    fun getActiveDownloadCount(): Flow<Int>
}

data class DownloadedAlbumInfo(
    val albumId: Long,
    val albumName: String,
    val artistName: String,
    val songCount: Int,
    val totalSize: Long
)
```

### 4.3 Add Entity to `PixelPlayDatabase`

Add `CachedSongEntity` to the `@Database(entities = [...])` annotation and add the DAO accessor method `abstract fun offlineCacheDao(): OfflineCacheDao`. Bump database version to **43**.

### 4.4 OfflineCacheRepository

```kotlin
// File: app/src/main/java/.../data/repository/OfflineCacheRepository.kt

@Singleton
class OfflineCacheRepository @Inject constructor(
    private val offlineCacheDao: OfflineCacheDao
) {
    // Query wrappers providing Flow-based and suspend-based access
    fun observeDownloadedSongs(): Flow<List<CachedSongEntity>> =
        offlineCacheDao.getDownloadedSongs()

    fun observeActiveDownloads(): Flow<Int> =
        offlineCacheDao.getActiveDownloadCount()

    suspend fun isCached(sourceType: Int, providerSongId: String): Boolean =
        offlineCacheDao.isSongCached(sourceType, providerSongId)

    suspend fun getCachedSong(sourceType: Int, providerSongId: String): CachedSongEntity? =
        offlineCacheDao.getCachedSong(sourceType, providerSongId)

    suspend fun markCompleted(entity: CachedSongEntity) {
        offlineCacheDao.markCompleted(
            id = entity.id,
            status = DownloadStatus.COMPLETED,
            filePath = entity.filePath,
            fileSize = entity.fileSize,
            downloadedAt = System.currentTimeMillis()
        )
    }

    suspend fun markFailed(id: Long) = offlineCacheDao.updateStatus(id, DownloadStatus.FAILED)
    suspend fun markDownloading(id: Long) = offlineCacheDao.updateStatus(id, DownloadStatus.DOWNLOADING)
    suspend fun markCancelled(id: Long) = offlineCacheDao.updateStatus(id, DownloadStatus.CANCELLED)

    suspend fun deleteCachedSong(id: Long) = offlineCacheDao.deleteById(id)

    suspend fun getEvictionCandidates(): List<CachedSongEntity> =
        offlineCacheDao.getSongsForEviction()

    suspend fun getTotalCacheSize(): Long = offlineCacheDao.getTotalCachedSize() ?: 0L

    suspend fun getInProgressDownloads(): List<CachedSongEntity> =
        offlineCacheDao.getInProgressDownloads()

    // Batch cache check for lists — efficient single query
    suspend fun getCachedStatusBatch(
        sourceType: Int,
        songIds: List<String>
    ): Map<String, Boolean> {
        val cached = offlineCacheDao.getCachedSongsBatch(sourceType, songIds)
        return songIds.associateWith { id ->
            cached.any { it.providerSongId == id }
        }
    }
}
```

---

## 5. Download Engine

### 5.1 StorageManager

```kotlin
// File: app/src/main/java/.../data/offline/StorageManager.kt

@Singleton
class OfflineStorageManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val CACHE_ROOT = "offline_cache"
        private const val AUDIO_DIR = "audio"
        private const val ARTWORK_DIR = "artwork"

        // Default quota: 2 GB per provider
        const val DEFAULT_QUOTA_BYTES = 2L * 1024 * 1024 * 1024
        const val MIN_QUOTA_BYTES = 256L * 1024 * 1024     // 256 MB minimum
        const val MAX_QUOTA_BYTES = 20L * 1024 * 1024 * 1024 // 20 GB maximum
    }

    private val cacheRoot: File get() =
        File(context.filesDir, CACHE_ROOT)  // App-specific, no permissions needed

    fun getAudioDir(sourceType: Int): File {
        val dir = File(cacheRoot, "$AUDIO_DIR/${sourceTypeToDir(sourceType)}")
        dir.mkdirs()
        return dir
    }

    fun getArtworkDir(): File {
        val dir = File(cacheRoot, ARTWORK_DIR)
        dir.mkdirs()
        return dir
    }

    fun generateAudioFileName(entity: CachedSongEntity): String {
        val extension = resolveExtension(entity.mimeType, entity.contentUriString)
        val sanitizedTitle = entity.title.replace(Regex("[/\\\\:*?\"<>|]"), "_")
        return "${entity.providerSongId}_${sanitizedTitle}.$extension"
    }

    fun getAudioFile(sourceType: Int, fileName: String): File =
        File(getAudioDir(sourceType), fileName)

    fun getArtworkFile(providerSongId: String): File =
        File(getArtworkDir(), "art_${providerSongId}.jpg")

    fun deleteFile(filePath: String): Boolean = File(filePath).delete()

    fun getCacheSize(): Long = cacheRoot.walkTopDown().sumOf { it.length() }

    fun clearAllCachedFiles() {
        cacheRoot.deleteRecursively()
    }

    fun clearSourceFiles(sourceType: Int) {
        getAudioDir(sourceType).deleteRecursively()
        getAudioDir(sourceType).mkdirs()  // Recreate directory
    }

    private fun sourceTypeToDir(sourceType: Int): String = when (sourceType) {
        SourceType.NAVIDROME -> "navidrome"
        SourceType.JELLYFIN -> "jellyfin"
        else -> "unknown"
    }

    private fun resolveExtension(mimeType: String?, contentUri: String): String {
        return when {
            mimeType?.contains("flac") == true -> "flac"
            mimeType?.contains("opus") == true -> "opus"
            mimeType?.contains("ogg") == true -> "ogg"
            mimeType?.contains("wav") == true -> "wav"
            mimeType?.contains("aac") == true -> "aac"
            mimeType?.contains("m4a") == true -> "m4a"
            mimeType?.contains("mp4") == true -> "m4a"
            mimeType?.contains("wma") == true -> "wma"
            mimeType?.contains("alac") == true -> "m4a"
            else -> "mp3"  // Default fallback
        }
    }
}
```

### 5.2 DownloadEngine

```kotlin
// File: app/src/main/java/.../data/offline/DownloadEngine.kt

@Singleton
class DownloadEngine @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val navidromeRepository: NavidromeRepository,
    private val jellyfinRepository: JellyfinRepository,
    private val storageManager: OfflineStorageManager,
    private val offlineCacheRepository: OfflineCacheRepository
) {
    /**
     * Downloads a song file from the provider.
     * Returns the final file path on success, null on failure.
     * Supports Range-header resume for interrupted downloads.
     */
    suspend fun downloadSong(
        entity: CachedSongEntity,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            // 1. Resolve the stream URL from the provider
            val streamUrl = resolveStreamUrl(entity)
                ?: return@withContext Result.failure(DownloadException("Failed to resolve stream URL"))

            // 2. Prepare output file
            val fileName = storageManager.generateAudioFileName(entity)
            val outputFile = storageManager.getAudioFile(entity.sourceType, fileName)
            val partialFile = File(outputFile.absolutePath + ".partial")

            // 3. Check for existing partial download (resume support)
            var downloadedBytes = 0L
            if (partialFile.exists()) {
                downloadedBytes = partialFile.length()
            }

            // 4. Build request with optional Range header
            val requestBuilder = Request.Builder().url(streamUrl)
            if (downloadedBytes > 0) {
                requestBuilder.header("Range", "bytes=$downloadedBytes-")
            }

            // 5. Execute download
            val response = okHttpClient.newCall(requestBuilder.build()).execute()

            if (!response.isSuccessful && response.code != 206) {
                return@withContext Result.failure(
                    DownloadException("Server returned ${response.code}")
                )
            }

            val body = response.body ?: return@withContext Result.failure(
                DownloadException("Empty response body")
            )

            val totalBytes = downloadedBytes + (body.contentLength().coerceAtLeast(0))

            // 6. Stream to file with progress
            val outputStream = FileOutputStream(partialFile, downloadedBytes > 0)
            body.byteStream().use { input ->
                outputStream.use { out ->
                    val buffer = ByteArray(32 * 1024)  // 32 KB chunks
                    var bytesRead: Int
                    var totalRead = downloadedBytes
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        out.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        onProgress(totalRead, totalBytes)
                    }
                }
            }

            // 7. Verify and rename partial -> final
            if (partialFile.length() > 0) {
                partialFile.renameTo(outputFile)
            }

            Result.success(outputFile)
        } catch (e: IOException) {
            Timber.e(e, "Download failed for ${entity.providerSongId}")
            Result.failure(DownloadException("Download failed: ${e.message}", e))
        } catch (e: Exception) {
            Timber.e(e, "Unexpected download error for ${entity.providerSongId}")
            Result.failure(DownloadException("Unexpected error: ${e.message}", e))
        }
    }

    /**
     * Downloads artwork for a cached song from the provider.
     */
    suspend fun downloadArtwork(entity: CachedSongEntity): String? = withContext(Dispatchers.IO) {
        try {
            val artworkFile = storageManager.getArtworkFile(entity.providerSongId)
            if (artworkFile.exists()) return@withContext artworkFile.absolutePath

            val artworkUrl = resolveArtworkUrl(entity) ?: return@withContext null

            val request = Request.Builder().url(artworkUrl).build()
            val response = okHttpClient.newCall(request).execute()

            if (!response.isSuccessful) return@withContext null

            response.body?.byteStream()?.use { input ->
                artworkFile.outputStream().use { out ->
                    input.copyTo(out)
                }
            }

            artworkFile.absolutePath.let {
                if (artworkFile.length() > 0) it else null
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to download artwork for ${entity.providerSongId}")
            null
        }
    }

    /**
     * Determines whether a file is still present and valid on disk.
     */
    fun verifyFileIntegrity(filePath: String, expectedSize: Long): Boolean {
        val file = File(filePath)
        return file.exists() && file.length() == expectedSize && file.length() > 0
    }

    /**
     * Resolves the stream URL using the appropriate provider repository.
     */
    private suspend fun resolveStreamUrl(entity: CachedSongEntity): String? {
        return when (entity.sourceType) {
            SourceType.NAVIDROME -> navidromeRepository.getStreamUrl(entity.providerSongId)
            SourceType.JELLYFIN -> jellyfinRepository.getStreamUrl(entity.providerSongId)
            else -> null
        }
    }

    /**
     * Resolves the artwork URL using the appropriate provider.
     */
    private suspend fun resolveArtworkUrl(entity: CachedSongEntity): String? {
        return when (entity.sourceType) {
            SourceType.NAVIDROME -> {
                // Navidrome cover art URL pattern
                // Use the repository's server URL and cover art endpoint
                null  // TODO: Implement via NavidromeApiService.getCoverArtUrl()
            }
            SourceType.JELLYFIN -> {
                // Jellyfin image URL pattern
                null  // TODO: Implement via JellyfinApiService.getImageUrl()
            }
            else -> null
        }
    }
}

class DownloadException(message: String, cause: Throwable? = null) : Exception(message, cause)
```

### 5.3 Quota Enforcement

The `DownloadManager` (facade) enforces quotas before starting new downloads:

```kotlin
// Logic within DownloadManager

suspend fun enforceQuota(sourceType: Int): Boolean {
    val currentSize = offlineCacheRepository.getTotalCacheSize()
    val quota = userPreferencesRepository.getOfflineCacheQuotaBytes()

    if (currentSize < quota) return true  // Under quota, proceed

    // Over quota: evict least recently accessed files
    val evictCandidates = offlineCacheRepository.getEvictionCandidates()
    var freed = 0L

    for (candidate in evictCandidates) {
        if (currentSize - freed < quota * 0.9) break  // Freed 10% below quota
        if (storageManager.deleteFile(candidate.filePath)) {
            offlineCacheRepository.deleteCachedSong(candidate.id)
            freed += candidate.fileSize
        }
    }

    return (currentSize - freed) < quota
}
```

---

## 6. OfflineCacheManager (Facade)

```kotlin
// File: app/src/main/java/.../data/offline/OfflineCacheManager.kt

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

    // ─── Query APIs ────────────────────────────────────────────

    fun observeDownloadedSongs(): Flow<List<CachedSongEntity>> =
        offlineCacheRepository.observeDownloadedSongs()

    fun observeActiveDownloadCount(): Flow<Int> =
        offlineCacheRepository.observeActiveDownloads()

    suspend fun isCached(sourceType: Int, providerSongId: String): Boolean =
        offlineCacheRepository.isCached(sourceType, providerSongId)

    suspend fun getCachedStatusBatch(
        sourceType: Int,
        songIds: List<String>
    ): Map<String, Boolean> = offlineCacheRepository.getCachedStatusBatch(sourceType, songIds)

    suspend fun getTotalCacheSize(): Long = offlineCacheRepository.getTotalCacheSize()

    suspend fun getCacheFileCount(): Int = offlineCacheRepository.getCachedSongCount()

    // ─── Download APIs ─────────────────────────────────────────

    /**
     * Enqueue a single song for download via WorkManager.
     */
    fun enqueueDownload(song: Song, sourceType: Int) {
        val workRequest = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(
                workDataOf(
                    DownloadWorker.KEY_SOURCE_TYPE to sourceType,
                    DownloadWorker.KEY_PROVIDER_SONG_ID to extractProviderId(song, sourceType),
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
            .addTag("download_${sourceType}_${extractProviderId(song, sourceType)}")
            .addTag("download_source_$sourceType")
            .build()

        workManager.enqueue(workRequest)
    }

    /**
     * Enqueue batch download for an album or playlist.
     * Returns the number of songs enqueued.
     */
    suspend fun enqueueBatchDownload(
        songs: List<Song>,
        sourceType: Int
    ): Int {
        var enqueued = 0
        for (song in songs) {
            val providerId = extractProviderId(song, sourceType)
            if (providerId != null && !isCached(sourceType, providerId)) {
                enqueueDownload(song, sourceType)
                enqueued++
            }
        }
        return enqueued
    }

    /**
     * Cancel a specific download or all downloads for a source.
     */
    fun cancelDownload(sourceType: Int, providerSongId: String) {
        workManager.cancelUniqueWork("download_${sourceType}_$providerSongId")
    }

    fun cancelAllDownloads(sourceType: Int) {
        workManager.cancelAllWorkByTag("download_source_$sourceType")
    }

    // ─── Deletion APIs ─────────────────────────────────────────

    /**
     * Delete a single cached song from disk and database.
     */
    suspend fun deleteCachedSong(id: Long, filePath: String) {
        storageManager.deleteFile(filePath)
        offlineCacheRepository.deleteCachedSong(id)
    }

    /**
     * Delete all cached songs for a given source type.
     */
    suspend fun deleteAllForSource(sourceType: Int) {
        val songs = offlineCacheRepository.getDownloadedSongsBySourceOnce(sourceType)
        songs.forEach { storageManager.deleteFile(it.filePath) }
        offlineCacheRepository.deleteAllForSource(sourceType)
        storageManager.clearSourceFiles(sourceType)
    }

    /**
     * Delete outdated or orphaned cache entries (files without DB entries, DB entries without files).
     */
    suspend fun cleanOrphanedEntries() {
        val allCached = offlineCacheRepository.getDownloadedSongsOnce()
        for (cached in allCached) {
            if (!downloadEngine.verifyFileIntegrity(cached.filePath, cached.fileSize)) {
                Timber.w("Orphaned DB entry: ${cached.providerSongId}, file missing")
                offlineCacheRepository.deleteCachedSong(cached.id)
            }
        }
        // TODO: Also scan files on disk without DB entries
    }

    // ─── Utility ───────────────────────────────────────────────

    private fun extractProviderId(song: Song, sourceType: Int): String? = when (sourceType) {
        SourceType.NAVIDROME -> song.navidromeId
        SourceType.JELLYFIN -> song.jellyfinId
        else -> null
    }
}
```

---

## 7. DownloadWorker (WorkManager)

```kotlin
// File: app/src/main/java/.../data/worker/DownloadWorker.kt

@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val offlineCacheRepository: OfflineCacheRepository,
    private val downloadEngine: DownloadEngine,
    private val storageManager: OfflineStorageManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val sourceType = inputData.getInt(KEY_SOURCE_TYPE, -1)
        val providerSongId = inputData.getString(KEY_PROVIDER_SONG_ID) ?: return Result.failure()

        // 1. Create or retrieve cache entity
        val existing = offlineCacheRepository.getCachedSong(sourceType, providerSongId)
        val entity = existing?.copy(
            downloadStatus = DownloadStatus.DOWNLOADING
        ) ?: createEntityFromInput().also {
            offlineCacheRepository.insert(it)
        }

        offlineCacheRepository.markDownloading(entity.id)

        // 2. Perform download with progress
        val result = downloadEngine.downloadSong(entity) { downloaded, total ->
            setProgressAsync(workDataOf(
                PROGRESS_DOWNLOADED to downloaded,
                PROGRESS_TOTAL to total
            ))
        }

        return when {
            result.isSuccess -> {
                val file = result.getOrThrow()
                offlineCacheRepository.markCompleted(
                    id = entity.id,
                    filePath = file.absolutePath,
                    fileSize = file.length(),
                    downloadedAt = System.currentTimeMillis()
                )

                // 3. Optionally download artwork in the background
                downloadArtworkInBackground(entity)

                Result.success()
            }
            result.isFailure -> {
                offlineCacheRepository.markFailed(entity.id)
                Result.retry()  // WorkManager will retry with backoff
            }
            else -> Result.failure()
        }
    }

    private suspend fun downloadArtworkInBackground(entity: CachedSongEntity) {
        try {
            val artworkPath = downloadEngine.downloadArtwork(entity)
            if (artworkPath != null) {
                offlineCacheRepository.updateArtworkPath(entity.id, artworkPath)
            }
        } catch (_: Exception) {
            // Artwork download failure is non-fatal
        }
    }

    private fun createEntityFromInput(): CachedSongEntity {
        return CachedSongEntity(
            sourceType = inputData.getInt(KEY_SOURCE_TYPE, -1),
            providerSongId = inputData.getString(KEY_PROVIDER_SONG_ID) ?: "",
            title = inputData.getString(KEY_SONG_TITLE) ?: "",
            artistName = inputData.getString(KEY_ARTIST_NAME) ?: "",
            albumName = inputData.getString(KEY_ALBUM_NAME) ?: "",
            albumId = inputData.getLong(KEY_ALBUM_ID, 0L),
            duration = inputData.getLong(KEY_DURATION, 0L),
            mimeType = inputData.getString(KEY_MIME_TYPE)?.takeIf { it.isNotBlank() },
            bitrate = inputData.getInt(KEY_BITRATE, 0).takeIf { it > 0 },
            filePath = "",  // Will be set on completion
            fileSize = 0L,
            downloadStatus = DownloadStatus.PENDING,
            contentUriString = inputData.getString(KEY_CONTENT_URI) ?: ""
        )
    }

    companion object {
        const val KEY_SOURCE_TYPE = "source_type"
        const val KEY_PROVIDER_SONG_ID = "provider_song_id"
        const val KEY_SONG_TITLE = "song_title"
        const val KEY_ARTIST_NAME = "artist_name"
        const val KEY_ALBUM_NAME = "album_name"
        const val KEY_ALBUM_ID = "album_id"
        const val KEY_DURATION = "duration"
        const val KEY_MIME_TYPE = "mime_type"
        const val KEY_BITRATE = "bitrate"
        const val KEY_CONTENT_URI = "content_uri"

        const val PROGRESS_DOWNLOADED = "downloaded_bytes"
        const val PROGRESS_TOTAL = "total_bytes"

        // Network constraint — require unmetered for large downloads by default
        // (user-configurable via preferences)
        fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
    }
}
```

### Constraints & Configuration

The `DownloadWorker` uses the following WorkManager configuration:

- **Network**: `CONNECTED` (not `UNMETERED` by default — user can opt into Wi-Fi-only in settings)
- **Battery**: Not low
- **Storage**: Not low (`STORAGE_NOT_LOW`)
- **Backoff**: Exponential backoff (30s, 60s, 120s... up to 5 retries)
- **Unique work name**: `"download_${sourceType}_${providerSongId}"` to prevent duplicate enqueues

---

## 8. Offline Playback Integration

### 8.1 Stream Proxy Extension

The key insight: **no changes to ExoPlayer or the playback pipeline**. Instead, extend `CloudStreamProxy` to intercept requests and serve cached files directly.

```kotlin
// Extend NavidromeStreamProxy

class NavidromeStreamProxy @Inject constructor(
    private val repository: NavidromeRepository,
    private val offlineCacheManager: OfflineCacheManager,
    okHttpClient: OkHttpClient
) : CloudStreamProxy<String>(okHttpClient) {

    // ... existing configuration ...

    override suspend fun resolveStreamUrl(id: String): String? {
        // 1. Check if the song is cached locally
        val cached = offlineCacheManager.getCachedSongSync(SourceType.NAVIDROME, id)
        if (cached != null && downloadEngine.verifyFileIntegrity(cached.filePath, cached.fileSize)) {
            // Serve from local file — the proxy will proxy from a local file:// URL
            offlineCacheManager.touchLastAccessed(cached.id)
            return cached.filePath  // Return local file path
        }

        // 2. Fall back to network stream
        return try {
            repository.getStreamUrl(id)
        } catch (e: Exception) {
            Timber.w(e, "Failed to resolve stream URL for song $id")
            null
        }
    }
}
```

**Critical detail**: `CloudStreamProxy.respondBytesWriter` currently streams from an OkHttp `Response` body. To handle local files, the proxy must be updated to also support `File` inputs. The modification is minimal:

In `CloudStreamProxy`, the streaming section (`call.respondBytesWriter`) currently reads from `body.byteStream()`. An additional path is added:

```kotlin
// Inside the Ktor route handler, after resolving the stream URL:
if (streamUrl.startsWith("file://") || streamUrl.startsWith("/")) {
    // Local file — serve directly
    val localFile = File(streamUrl.removePrefix("file://"))
    if (!localFile.exists()) {
        call.respond(HttpStatusCode.NotFound, "Cached file not found")
        return@get
    }

    call.response.header("Accept-Ranges", "bytes")
    call.response.header("Content-Length", localFile.length().toString())

    call.respondBytesWriter(contentType = ContentType.Audio.Any) {
        withContext(Dispatchers.IO) {
            localFile.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    writeFully(buffer, 0, bytesRead)
                }
            }
        }
    }
    return@get
}
```

### 8.2 Offline Detection in PlayerViewModel

```kotlin
// Extend PlayerViewModel or create an offline-aware wrapper

class OfflineAwarePlayerHelper @Inject constructor(
    private val context: Context,
    private val offlineCacheManager: OfflineCacheManager
) {
    /**
     * Returns whether the device currently has network connectivity.
     */
    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * For a given song, returns the most appropriate playback mechanism:
     * - Cached file → local file path
     * - Online → stream proxy URL
     * - Offline + not cached → null (show "unavailable" state)
     */
    suspend fun resolvePlaybackUri(song: Song): String? {
        val sourceType = SourceType.fromContentUri(song.contentUriString)
        val providerId = extractProviderId(song, sourceType) ?: return song.contentUriString

        val cached = offlineCacheManager.getCachedSong(sourceType, providerId)
        if (cached != null) {
            val file = File(cached.filePath)
            if (file.exists()) {
                return cached.filePath  // Play from local cache
            }
        }

        return if (isOnline()) {
            song.contentUriString  // Play via stream proxy
        } else {
            null  // Offline and not cached
        }
    }
}
```

### 8.3 Service Layer Changes

`MusicService` (MediaLibraryService) needs to handle the case where a cached song's file URI is used directly by ExoPlayer. Currently, all cloud songs use `contentUriString` URIs like `navidrome://id`. With offline caching:

1. If the song is cached, replace the media item's URI with the local file path
2. Otherwise, use the existing proxy URI resolution

This can be done in `MusicRepositoryImpl` or in the playback preparation logic where `Song` → `MediaItem` conversion happens.

---

## 9. User Preferences

### New Preferences in `UserPreferencesRepository`

```kotlin
// Add to PreferencesKeys object
val OFFLINE_CACHE_QUOTA_MB = intPreferencesKey("offline_cache_quota_mb")
val OFFLINE_WIFI_ONLY = booleanPreferencesKey("offline_wifi_only")
val OFFLINE_CACHE_NAVIDROME_ENABLED = booleanPreferencesKey("offline_cache_navidrome_enabled")
val OFFLINE_CACHE_JELLYFIN_ENABLED = booleanPreferencesKey("offline_cache_jellyfin_enabled")

// Default values
const val DEFAULT_OFFLINE_CACHE_QUOTA_MB = 2048  // 2 GB
const val DEFAULT_OFFLINE_WIFI_ONLY = false
const val DEFAULT_OFFLINE_CACHE_NAVIDROME_ENABLED = true
const val DEFAULT_OFFLINE_CACHE_JELLYFIN_ENABLED = true

// Flow and setter for each preference
val offlineCacheQuotaMbFlow: Flow<Int> =
    pref { it[PreferencesKeys.OFFLINE_CACHE_QUOTA_MB] ?: DEFAULT_OFFLINE_CACHE_QUOTA_MB }

val offlineWifiOnlyFlow: Flow<Boolean> =
    pref { it[PreferencesKeys.OFFLINE_WIFI_ONLY] ?: DEFAULT_OFFLINE_WIFI_ONLY }

suspend fun setOfflineCacheQuotaMb(quotaMb: Int) {
    dataStore.edit { it[PreferencesKeys.OFFLINE_CACHE_QUOTA_MB] = quotaMb.coerceIn(256, 20480) }
}

suspend fun setOfflineWifiOnly(wifiOnly: Boolean) {
    dataStore.edit { it[PreferencesKeys.OFFLINE_WIFI_ONLY] = wifiOnly }
}
```

---

## 10. UI Layer

### 10.1 DownloadViewModel

```kotlin
// File: app/src/main/java/.../presentation/viewmodel/DownloadViewModel.kt

@HiltViewModel
class DownloadViewModel @Inject constructor(
    private val offlineCacheManager: OfflineCacheManager,
    private val navidromeRepository: NavidromeRepository,
    private val jellyfinRepository: JellyfinRepository,
    private val musicRepository: MusicRepository
) : ViewModel() {

    // Observable UI state
    data class DownloadUiState(
        val downloadedSongs: List<CachedSongEntity> = emptyList(),
        val activeDownloadCount: Int = 0,
        val totalCacheSize: Long = 0L,
        val cacheQuotaBytes: Long = 2L * 1024 * 1024 * 1024,
        val isNavidromeConnected: Boolean = false,
        val isJellyfinConnected: Boolean = false
    )

    private val _uiState = MutableStateFlow(DownloadUiState())
    val uiState: StateFlow<DownloadUiState> = _uiState.asStateFlow()

    // Individual download state per song (is it cached? is it downloading?)
    private val _cachedStatus = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val cachedStatus: StateFlow<Map<String, Boolean>> = _cachedStatus.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                offlineCacheManager.observeDownloadedSongs(),
                offlineCacheManager.observeActiveDownloadCount(),
                userPreferencesRepository.offlineCacheQuotaMbFlow
            ) { songs, activeCount, quotaMb ->
                DownloadUiState(
                    downloadedSongs = songs,
                    activeDownloadCount = activeCount,
                    totalCacheSize = songs.sumOf { it.fileSize },
                    cacheQuotaBytes = quotaMb * 1024L * 1024L,
                    isNavidromeConnected = navidromeRepository.isLoggedIn(),
                    isJellyfinConnected = jellyfinRepository.isLoggedIn()
                )
            }.collect { _uiState.value = it }
        }
    }

    // ─── Actions ───────────────────────────────────────────────

    fun downloadSong(song: Song) {
        val sourceType = SourceType.fromContentUri(song.contentUriString)
        // Determine provider ID
        val providerId = when (sourceType) {
            SourceType.NAVIDROME -> song.navidromeId
            SourceType.JELLYFIN -> song.jellyfinId
            else -> return
        }
        if (providerId != null) {
            offlineCacheManager.enqueueDownload(song, sourceType)
        }
    }

    fun downloadAlbum(songs: List<Song>) {
        if (songs.isEmpty()) return
        val sourceType = SourceType.fromContentUri(songs.first().contentUriString)
        viewModelScope.launch {
            offlineCacheManager.enqueueBatchDownload(songs, sourceType)
        }
    }

    fun deleteCachedSong(id: Long, filePath: String) {
        viewModelScope.launch {
            offlineCacheManager.deleteCachedSong(id, filePath)
        }
    }

    fun cancelDownload(sourceType: Int, providerSongId: String) {
        offlineCacheManager.cancelDownload(sourceType, providerSongId)
    }

    /**
     * Check cache status for a list of song IDs.
     */
    fun checkCacheStatus(songs: List<Song>) {
        viewModelScope.launch {
            // Group by source type for efficient batch queries
            songs.groupBy { SourceType.fromContentUri(it.contentUriString) }
                .forEach { (sourceType, group) ->
                    val providerIds = group.mapNotNull { extractProviderId(it, sourceType) }
                    val status = offlineCacheManager.getCachedStatusBatch(sourceType, providerIds)
                    _cachedStatus.value = _cachedStatus.value + status
                }
        }
    }

    private fun extractProviderId(song: Song, sourceType: Int): String? = when (sourceType) {
        SourceType.NAVIDROME -> song.navidromeId
        SourceType.JELLYFIN -> song.jellyfinId
        else -> null
    }
}
```

### 10.2 UI Components

New screens/components to be created:

| Component                   | Description                                                                                                                          |
| --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| `DownloadsScreen`           | Main downloads management screen — lists all cached songs grouped by provider, shows storage usage, allows deletion and cancellation |
| `DownloadBadge`             | Small overlay icon on song rows showing download status (cached/downloading/not cached)                                              |
| `DownloadProgressIndicator` | Circular or linear progress indicator for active downloads                                                                           |
| `BatchDownloadDialog`       | Confirmation dialog showing estimated size when downloading albums/playlists                                                         |
| `StorageQuotaBar`           | Visual progress bar showing used vs. total cache quota                                                                               |
| `DownloadSettingsSheet`     | Bottom sheet with cache quota, Wi-Fi-only toggle, per-provider enable/disable                                                        |

### 10.3 Integration Points in Existing UI

| Screen                                         | Integration                                                                                                |
| ---------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| **Song list / album detail / playlist detail** | Add download button (or long-press menu) on each song; add "Download All" button on album/playlist headers |
| **Player screen**                              | Show cached/download indicator; when offline and song is cached, show "Offline" badge                      |
| **Search results**                             | Show download status (badge)                                                                               |
| **Navigation drawer**                          | Add "Downloads" entry with active download count badge                                                     |
| **Now playing queue**                          | Show cache status per queue item                                                                           |

---

## 11. Background Workers Summary

| Worker                              | Purpose                                                       | Triggers                      | Constraints                        |
| ----------------------------------- | ------------------------------------------------------------- | ----------------------------- | ---------------------------------- |
| `DownloadWorker`                    | Download a single song file                                   | User taps "Download"          | Network CONNECTED, STORAGE_NOT_LOW |
| `CacheCleanupWorker`                | Periodic cleanup of orphaned entries, stale partial downloads | Periodic (daily), app startup | None                               |
| (Future) `SyncCachedMetadataWorker` | Refresh metadata for cached songs from provider               | Periodic (weekly)             | Network CONNECTED                  |

### CacheCleanupWorker

```kotlin
@HiltWorker
class CacheCleanupWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val offlineCacheManager: OfflineCacheManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // 1. Remove stale/failed download entries
        // 2. Verify file integrity (check file exists for all COMPLETED entries)
        // 3. Delete orphaned files (files on disk without DB entries)
        // 4. Enforce quota (evict oldest if over)
        offlineCacheManager.cleanOrphanedEntries()
        offlineCacheManager.enforceQuota()
        return Result.success()
    }

    companion object {
        fun periodicCleanup() = PeriodicWorkRequestBuilder<CacheCleanupWorker>(
            24, TimeUnit.HOURS
        ).build()
    }
}
```

---

## 12. DI Registration (AppModule)

Add to `AppModule`:

```kotlin
@Provides
@Singleton
fun provideOfflineCacheDao(database: PixelPlayDatabase): OfflineCacheDao {
    return database.offlineCacheDao()
}

@Provides
@Singleton
fun provideOfflineCacheRepository(dao: OfflineCacheDao): OfflineCacheRepository {
    return OfflineCacheRepository(dao)
}

@Provides
@Singleton
fun provideOfflineStorageManager(@ApplicationContext context: Context): OfflineStorageManager {
    return OfflineStorageManager(context)
}

@Provides
@Singleton
fun provideDownloadEngine(
    okHttpClient: OkHttpClient,
    navidromeRepository: NavidromeRepository,
    jellyfinRepository: JellyfinRepository,
    storageManager: OfflineStorageManager,
    offlineCacheRepository: OfflineCacheRepository
): DownloadEngine {
    return DownloadEngine(
        okHttpClient, navidromeRepository, jellyfinRepository,
        storageManager, offlineCacheRepository
    )
}

@Provides
@Singleton
fun provideOfflineCacheManager(
    offlineCacheRepository: OfflineCacheRepository,
    downloadEngine: DownloadEngine,
    storageManager: OfflineStorageManager,
    userPreferencesRepository: UserPreferencesRepository,
    workManager: WorkManager,
    @ApplicationContext context: Context
): OfflineCacheManager {
    return OfflineCacheManager(
        offlineCacheRepository, downloadEngine, storageManager,
        userPreferencesRepository, workManager, context
    )
}
```

---

## 13. Implementation Phases

### Phase 1: Foundation (Estimated: 3-4 days)

| Task                                               | Files                                           | Details                                    |
| -------------------------------------------------- | ----------------------------------------------- | ------------------------------------------ |
| 1.1 Create `CachedSongEntity`                      | `data/database/CachedSongEntity.kt`             | Room entity with all fields                |
| 1.2 Create `OfflineCacheDao`                       | `data/database/OfflineCacheDao.kt`              | All CRUD and query methods                 |
| 1.3 Add entity/DAO to `PixelPlayDatabase`          | `data/database/PixelPlayDatabase.kt`            | Bump version to 43, add migration          |
| 1.4 Create `OfflineStorageManager`                 | `data/offline/OfflineStorageManager.kt`         | File path management, extension resolution |
| 1.5 Create `OfflineCacheRepository`                | `data/repository/OfflineCacheRepository.kt`     | Repository wrapping DAO                    |
| 1.6 Register DI in `AppModule`                     | `di/AppModule.kt`                               | All new @Provides methods                  |
| 1.7 Add preferences to `UserPreferencesRepository` | `data/preferences/UserPreferencesRepository.kt` | Quota, Wi-Fi, per-provider toggles         |

### Phase 2: Download Engine (Estimated: 4-5 days)

| Task                                      | Files                                      | Details                                 |
| ----------------------------------------- | ------------------------------------------ | --------------------------------------- |
| 2.1 Create `DownloadEngine`               | `data/offline/DownloadEngine.kt`           | OkHttp-based download with Range resume |
| 2.2 Create `DownloadWorker`               | `data/worker/DownloadWorker.kt`            | WorkManager worker with progress        |
| 2.3 Create `OfflineCacheManager` (facade) | `data/offline/OfflineCacheManager.kt`      | Orchestrates all operations             |
| 2.4 Implement quota enforcement           | `data/offline/OfflineCacheManager.kt`      | LRU eviction logic                      |
| 2.5 Implement artwork caching             | `DownloadEngine.downloadArtwork()`         | Provider-specific artwork URLs          |
| 2.6 Create `CacheCleanupWorker`           | `data/worker/CacheCleanupWorker.kt`        | Periodic cleanup                        |
| 2.7 Register workers with Hilt            | Update `PixelPlayApplication.kt` if needed | Ensure `@HiltWorker` works              |

### Phase 3: Offline Playback (Estimated: 2-3 days)

| Task                                          | Files                                      | Details                                             |
| --------------------------------------------- | ------------------------------------------ | --------------------------------------------------- |
| 3.1 Extend `CloudStreamProxy` for local files | `data/stream/CloudStreamProxy.kt`          | Add local file serving path in Ktor handler         |
| 3.2 Update `NavidromeStreamProxy`             | `data/navidrome/NavidromeStreamProxy.kt`   | Inject `OfflineCacheManager`, check cache first     |
| 3.3 Update `JellyfinStreamProxy`              | `data/jellyfin/JellyfinStreamProxy.kt`     | Same as above                                       |
| 3.4 Create offline-aware playback helper      | `data/offline/OfflineAwarePlayerHelper.kt` | Connectivity check, resolve playback URI            |
| 3.5 Integrate into `MusicService`             | `data/service/MusicService.kt`             | Wire up offline resolution in MediaItem preparation |

### Phase 4: UI (Estimated: 4-5 days)

| Task                                                    | Files                                            | Details                          |
| ------------------------------------------------------- | ------------------------------------------------ | -------------------------------- |
| 4.1 Create `DownloadViewModel`                          | `presentation/viewmodel/DownloadViewModel.kt`    | UI state, actions                |
| 4.2 Create `DownloadsScreen`                            | `presentation/screens/DownloadsScreen.kt`        | Main downloads management screen |
| 4.3 Create `DownloadBadge` composable                   | `presentation/components/DownloadBadge.kt`       | Inline download status indicator |
| 4.4 Create `StorageQuotaBar`                            | `presentation/components/StorageQuotaBar.kt`     | Visual quota usage               |
| 4.5 Create `BatchDownloadDialog`                        | `presentation/components/BatchDownloadDialog.kt` | Confirmation dialog              |
| 4.6 Add download buttons to Song/Album/Playlist screens | Various existing screens                         | Download single, download all    |
| 4.7 Add "Downloads" to navigation                       | `presentation/navigation/`                       | New route, nav item with badge   |
| 4.8 Create offline settings UI                          | `presentation/screens/SettingsScreen.kt`         | Or new settings screen           |

### Phase 5: Polish & Testing (Estimated: 3-4 days)

| Task                                                          | Details                                       |
| ------------------------------------------------------------- | --------------------------------------------- |
| 5.1 Error handling — retry logic, partial file cleanup        | Ensure robust failure recovery                |
| 5.2 Offline mode testing — airplane mode playback             | Verify cached songs play without network      |
| 5.3 Storage edge cases — device runs out of space             | Graceful degradation, user notification       |
| 5.4 Background download testing — app killed, process restart | WorkManager verification                      |
| 5.5 Concurrent download testing — multiple songs              | Queue management, progress tracking           |
| 5.6 Large batch testing — download 100+ songs                 | Performance, quota enforcement                |
| 5.7 Permission edge cases — storage permission revoked        | App-specific storage (no special permissions) |
| 5.8 DB migration testing — upgrade from version 42→43         | Ensure no data loss                           |
| 5.9 Accessibility — content descriptions for download UI      | TalkBack support                              |

**Total estimated effort: 16-21 days**

---

## 14. Edge Cases & Error Handling

| Edge Case                                           | Handling Strategy                                                                                             |
| --------------------------------------------------- | ------------------------------------------------------------------------------------------------------------- |
| **Network drops mid-download**                      | Partial file saved as `.partial`; `Range` header used on retry to resume                                      |
| **Server returns 404/403 during download**          | Mark as `FAILED`; WorkManager retries with exponential backoff (max 5)                                        |
| **Storage quota exceeded**                          | Block new downloads; evict LRU cached files; show user notification with quota bar                            |
| **Device storage full**                             | `IOException` during write → fail download; `CacheCleanupWorker` frees space next cycle                       |
| **File deleted externally (user via file manager)** | `verifyFileIntegrity()` catches on next access; DB entry cleaned up                                           |
| **Provider credentials expire**                     | Download fails; user must re-authenticate via existing provider auth flow                                     |
| **Song deleted from provider**                      | Cached file remains usable; marked as "unavailable for re-download" metadata                                  |
| **App uninstall/reinstall**                         | `Context.filesDir` is cleared; DB wiped; fresh start. No orphan issues.                                       |
| **Multiple rapid downloads**                        | WorkManager queues them; max concurrency = `workManagerConfiguration.minJobCount` (default 3 on most devices) |
| **Download same song twice**                        | Unique tag prevents duplicate WorkManager enqueue; `OnConflictStrategy.REPLACE` handles re-downloads          |
| **Upgrade app (DB migration)**                      | `CachedSongEntity` and `OfflineCacheDao` are new tables — no migration needed for existing tables             |
| **Roaming**                                         | Check `ConnectivityManager` metered network flag; respect Wi-Fi-only preference                               |
| **Very large files (hi-res FLAC > 100 MB)**         | Chunked download with progress; stream directly to file (no memory buffer)                                    |

---

## 15. File Summary

### New Files to Create

| #   | File Path                                                | Purpose                                        |
| --- | -------------------------------------------------------- | ---------------------------------------------- |
| 1   | `app/.../data/database/CachedSongEntity.kt`              | Room entity for cached songs                   |
| 2   | `app/.../data/database/OfflineCacheDao.kt`               | DAO for cached songs                           |
| 3   | `app/.../data/repository/OfflineCacheRepository.kt`      | Repository wrapping OfflineCacheDao            |
| 4   | `app/.../data/offline/OfflineStorageManager.kt`          | File system management                         |
| 5   | `app/.../data/offline/DownloadEngine.kt`                 | OkHttp download logic with resume              |
| 6   | `app/.../data/offline/OfflineCacheManager.kt`            | Central facade orchestrating all operations    |
| 7   | `app/.../data/offline/OfflineAwarePlayerHelper.kt`       | Connectivity + cache-aware playback resolution |
| 8   | `app/.../data/worker/DownloadWorker.kt`                  | WorkManager download worker                    |
| 9   | `app/.../data/worker/CacheCleanupWorker.kt`              | Periodic cache maintenance                     |
| 10  | `app/.../presentation/viewmodel/DownloadViewModel.kt`    | UI state management                            |
| 11  | `app/.../presentation/screens/DownloadsScreen.kt`        | Main downloads management screen               |
| 12  | `app/.../presentation/components/DownloadBadge.kt`       | Download status indicator                      |
| 13  | `app/.../presentation/components/StorageQuotaBar.kt`     | Storage usage visualization                    |
| 14  | `app/.../presentation/components/BatchDownloadDialog.kt` | Batch confirmation dialog                      |

### Files to Modify

| #   | File Path                                               | Changes                                                                         |
| --- | ------------------------------------------------------- | ------------------------------------------------------------------------------- |
| 1   | `app/.../data/database/PixelPlayDatabase.kt`            | Add `CachedSongEntity` to entities, add `offlineCacheDao()`, bump version to 43 |
| 2   | `app/.../di/AppModule.kt`                               | Add @Provides for all new classes                                               |
| 3   | `app/.../data/preferences/UserPreferencesRepository.kt` | Add cache quota, Wi-Fi-only, per-provider toggles                               |
| 4   | `app/.../data/stream/CloudStreamProxy.kt`               | Add local file serving path in Ktor handler                                     |
| 5   | `app/.../data/navidrome/NavidromeStreamProxy.kt`        | Inject `OfflineCacheManager`, check cache before network                        |
| 6   | `app/.../data/jellyfin/JellyfinStreamProxy.kt`          | Same as above                                                                   |
| 7   | `app/.../data/service/MusicService.kt`                  | Wire offline-aware URI resolution                                               |
| 8   | `app/.../presentation/navigation/`                      | Add Downloads route                                                             |
| 9   | Various screen files                                    | Add download buttons and badges                                                 |

---

## 16. Future Enhancements (Out of Scope for V1)

| Feature                                                                        | Rationale                                                                       |
| ------------------------------------------------------------------------------ | ------------------------------------------------------------------------------- |
| **Smart prefetch** (cache next N songs in queue)                               | Algorithm design needed; user-controlled downloads first                        |
| **Streaming cache** (cache on play, not just on explicit download)             | Changes playback contract; explicit download is cleaner                         |
| **Cross-provider cache unification** (single "Downloads" regardless of source) | V2 UX improvement                                                               |
| **Encrypted cache**                                                            | Storage is app-specific already; encryption adds complexity with little benefit |
| **Cloud sync of download state**                                               | Requires PixelPlayer account infrastructure                                     |
| **Adaptive quality downloads** (download lower bitrate)                        | Provider APIs may not support transcoding on download                           |
| **Download scheduling** (download overnight)                                   | V2 feature; WorkManager periodic constraints could enable this                  |

---

## Appendix A: Migration SQL (Version 42 → 43)

```sql
CREATE TABLE IF NOT EXISTS cached_songs (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    source_type INTEGER NOT NULL,
    provider_song_id TEXT NOT NULL,
    title TEXT NOT NULL,
    artist_name TEXT NOT NULL,
    album_name TEXT NOT NULL,
    album_id INTEGER NOT NULL,
    duration INTEGER NOT NULL,
    mime_type TEXT,
    bitrate INTEGER,
    file_path TEXT NOT NULL,
    file_size INTEGER NOT NULL,
    artwork_path TEXT,
    download_status TEXT NOT NULL DEFAULT 'PENDING',
    downloaded_bytes INTEGER NOT NULL DEFAULT 0,
    downloaded_at INTEGER NOT NULL DEFAULT 0,
    last_accessed INTEGER NOT NULL DEFAULT 0,
    content_uri_string TEXT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS index_cached_songs_source_song
    ON cached_songs(source_type, provider_song_id);
CREATE INDEX IF NOT EXISTS index_cached_songs_status
    ON cached_songs(download_status);
CREATE INDEX IF NOT EXISTS index_cached_songs_last_accessed
    ON cached_songs(last_accessed);
```

---

## Appendix B: Example Flow — User Downloads an Album

```
1. User opens Album detail screen (Navidrome album)
2. User taps "Download All" button
3. DownloadViewModel.downloadAlbum(songs) called
4. OfflineCacheManager.enqueueBatchDownload():
   a. For each song not already cached:
      - Create CachedSongEntity with PENDING status
      - Enqueue DownloadWorker via WorkManager
5. WorkManager executes DownloadWorker:
   a. Create/update CachedSongEntity → DOWNLOADING
   b. Resolve stream URL via NavidromeRepository.getStreamUrl()
   c. Download file with progress → write to offline_cache/audio/navidrome/
   d. On success: update CachedSongEntity → COMPLETED
   e. Artwork download (background, non-blocking)
6. User goes offline (airplane mode)
7. User plays a song from the album
8. NavidromeStreamProxy.resolveStreamUrl():
   a. Checks OfflineCacheManager → finds COMPLETED entry
   b. Returns local file path
   c. Proxy serves file via Ktor localhost server
   d. ExoPlayer plays cached file transparently
9. User checks Downloads screen → sees album with all songs cached, 45 MB used
```
