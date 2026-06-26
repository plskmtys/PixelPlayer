package com.theveloper.pixelplay.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.theveloper.pixelplay.data.database.CachedSongEntity
import com.theveloper.pixelplay.data.database.DownloadStatus
import com.theveloper.pixelplay.data.offline.DownloadEngine
import com.theveloper.pixelplay.data.offline.OfflineStorageManager
import com.theveloper.pixelplay.data.repository.OfflineCacheRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber

/**
 * WorkManager worker that downloads a single song file from a cloud provider
 * (Navidrome or Jellyfin) for offline playback.
 *
 * Supports:
 * - Range-header resume for interrupted downloads
 * - Progress reporting via setProgressAsync
 * - Automatic retry with exponential backoff on failure
 * - Best-effort artwork download after successful audio download
 */
@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val offlineCacheRepository: OfflineCacheRepository,
    private val downloadEngine: DownloadEngine,
    private val storageManager: OfflineStorageManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // ── Read input parameters ──────────────────────────────────
        val sourceType = inputData.getInt(KEY_SOURCE_TYPE, -1)
        if (sourceType == -1) {
            Timber.e("DownloadWorker: Missing source_type")
            return Result.failure()
        }

        val providerSongId = inputData.getString(KEY_PROVIDER_SONG_ID)
        if (providerSongId.isNullOrBlank()) {
            Timber.e("DownloadWorker: Missing provider_song_id")
            return Result.failure()
        }

        // ── Create or retrieve cache entity ────────────────────────
        val existing = offlineCacheRepository.getCachedSong(sourceType, providerSongId)

        // If already completed, skip
        if (existing != null && existing.downloadStatus == DownloadStatus.COMPLETED) {
            if (downloadEngine.verifyFileIntegrity(existing.filePath, existing.fileSize)) {
                Timber.d("Song already cached and verified: $providerSongId")
                return Result.success()
            }
            // File missing — re-download
        }

        val entity = existing?.copy(downloadStatus = DownloadStatus.DOWNLOADING)
            ?: createEntityFromInput(sourceType, providerSongId)

        val entityId = if (existing != null) {
            offlineCacheRepository.markDownloading(existing.id)
            existing.id
        } else {
            offlineCacheRepository.insert(entity)
        }

        Timber.d("DownloadWorker: Starting download for $providerSongId (entity=$entityId)")

        // ── Perform download with progress ─────────────────────────
        val result = downloadEngine.downloadSong(entity) { downloaded, total ->
            setProgressAsync(
                workDataOf(
                    PROGRESS_DOWNLOADED to downloaded,
                    PROGRESS_TOTAL to total
                )
            )
        }

        return when {
            result.isSuccess -> {
                val file = result.getOrThrow()
                offlineCacheRepository.markCompleted(
                    id = entityId,
                    filePath = file.absolutePath,
                    fileSize = file.length()
                )

                // Download artwork as best-effort (non-blocking for result)
                try {
                    val artworkPath = downloadEngine.downloadArtwork(entity)
                    if (artworkPath != null) {
                        offlineCacheRepository.updateArtworkPath(entityId, artworkPath)
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Artwork download failed (non-fatal) for $providerSongId")
                }

                Timber.d("DownloadWorker: Success for $providerSongId")
                Result.success()
            }
            result.isFailure -> {
                val error = result.exceptionOrNull()?.message ?: "Unknown error"
                Timber.w(error, "DownloadWorker: Failed for $providerSongId, will retry")
                offlineCacheRepository.markFailed(entityId)
                Result.retry() // WorkManager retries with exponential backoff
            }
            else -> Result.failure()
        }
    }

    // ─── Helpers ───────────────────────────────────────────────────

    private fun createEntityFromInput(
        sourceType: Int,
        providerSongId: String
    ): CachedSongEntity {
        return CachedSongEntity(
            sourceType = sourceType,
            providerSongId = providerSongId,
            title = inputData.getString(KEY_SONG_TITLE) ?: "",
            artistName = inputData.getString(KEY_ARTIST_NAME) ?: "",
            albumName = inputData.getString(KEY_ALBUM_NAME) ?: "",
            albumId = inputData.getLong(KEY_ALBUM_ID, 0L),
            duration = inputData.getLong(KEY_DURATION, 0L),
            mimeType = inputData.getString(KEY_MIME_TYPE)?.takeIf { it.isNotBlank() },
            bitrate = inputData.getInt(KEY_BITRATE, 0).takeIf { it > 0 },
            filePath = "", // Set on completion
            fileSize = 0L,
            downloadStatus = DownloadStatus.PENDING,
            contentUriString = inputData.getString(KEY_CONTENT_URI) ?: ""
        )
    }

    // ─── Companion ─────────────────────────────────────────────────

    companion object {
        // Input keys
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

        // Progress keys
        const val PROGRESS_DOWNLOADED = "downloaded_bytes"
        const val PROGRESS_TOTAL = "total_bytes"

        /** Work constraints: network connected, storage not low. */
        val DEFAULT_CONSTRAINTS: Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresStorageNotLow(true)
            .build()
    }
}
