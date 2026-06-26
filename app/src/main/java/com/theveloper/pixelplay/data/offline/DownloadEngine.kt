package com.theveloper.pixelplay.data.offline

import com.theveloper.pixelplay.data.database.CachedSongEntity
import com.theveloper.pixelplay.data.database.JellyfinDao
import com.theveloper.pixelplay.data.database.NavidromeDao
import com.theveloper.pixelplay.data.database.SourceType
import com.theveloper.pixelplay.data.jellyfin.JellyfinRepository
import com.theveloper.pixelplay.data.navidrome.NavidromeRepository
import com.theveloper.pixelplay.data.repository.OfflineCacheRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Low-level download engine that performs the actual HTTP download of audio files
 * from cloud providers (Navidrome, Jellyfin) using OkHttp.
 *
 * Supports:
 * - Range-header resume for interrupted downloads
 * - Chunked streaming to disk (no memory buffering)
 * - Progress callbacks
 * - Artwork download alongside audio
 * - File integrity verification
 */
@Singleton
class DownloadEngine @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val navidromeRepository: NavidromeRepository,
    private val jellyfinRepository: JellyfinRepository,
    private val navidromeDao: NavidromeDao,
    private val jellyfinDao: JellyfinDao,
    private val storageManager: OfflineStorageManager,
    private val offlineCacheRepository: OfflineCacheRepository
) {
    companion object {
        private const val BUFFER_SIZE = 32 * 1024 // 32 KB
    }

    /**
     * Downloads a song file from the provider.
     *
     * @param entity The cache entity representing the song to download
     * @param onProgress Callback: (downloadedBytes, totalBytes). Called on every chunk.
     * @return Result containing the downloaded [File] on success
     */
    suspend fun downloadSong(
        entity: CachedSongEntity,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            // 1. Resolve the stream URL from the provider
            val streamUrl = resolveStreamUrl(entity)
                ?: return@withContext Result.failure(
                    DownloadException("Failed to resolve stream URL for providerSongId=${entity.providerSongId}")
                )

            // 2. Prepare output file and partial file
            val fileName = storageManager.generateAudioFileName(entity)
            val outputFile = storageManager.getAudioFile(entity.sourceType, fileName)

            // If final file already exists and is valid, return it
            if (outputFile.exists() && outputFile.length() > 0) {
                return@withContext Result.success(outputFile)
            }

            val partialFile = File(outputFile.absolutePath + ".partial")

            // 3. Check for existing partial download (resume support)
            var downloadedBytes = 0L
            if (partialFile.exists()) {
                downloadedBytes = partialFile.length()
                Timber.d("Resuming download from $downloadedBytes bytes for ${entity.providerSongId}")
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
                    DownloadException("Server returned ${response.code} for ${entity.providerSongId}")
                )
            }

            val body = response.body
                ?: return@withContext Result.failure(DownloadException("Empty response body"))

            val totalBytes = downloadedBytes + body.contentLength().coerceAtLeast(0)

            // 6. Stream to file with progress reporting
            val outputStream = FileOutputStream(partialFile, downloadedBytes > 0)
            body.byteStream().use { input ->
                outputStream.use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesRead: Int
                    var totalRead = downloadedBytes
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        out.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        onProgress(totalRead, totalBytes)
                    }
                }
            }

            // 7. Verify and rename partial → final
            val finalSize = partialFile.length()
            if (finalSize > 0) {
                // Remove existing final file first (handles Windows rename quirks)
                outputFile.delete()
                if (partialFile.renameTo(outputFile)) {
                    Timber.d("Download complete: ${outputFile.absolutePath} ($finalSize bytes)")
                    Result.success(outputFile)
                } else {
                    // Rename failed — try copy as fallback
                    partialFile.copyTo(outputFile, overwrite = true)
                    partialFile.delete()
                    Result.success(outputFile)
                }
            } else {
                Result.failure(DownloadException("Downloaded file is empty"))
            }
        } catch (e: IOException) {
            Timber.e(e, "Download I/O error for ${entity.providerSongId}")
            Result.failure(DownloadException("Download I/O error: ${e.message}", e))
        } catch (e: Exception) {
            Timber.e(e, "Unexpected download error for ${entity.providerSongId}")
            Result.failure(DownloadException("Unexpected error: ${e.message}", e))
        }
    }

    /**
     * Downloads album artwork for a cached song.
     *
     * @return The absolute path to the artwork file, or null if unavailable
     */
    suspend fun downloadArtwork(entity: CachedSongEntity): String? = withContext(Dispatchers.IO) {
        try {
            val artworkFile = storageManager.getArtworkFile(entity.providerSongId)
            if (artworkFile.exists() && artworkFile.length() > 0) {
                return@withContext artworkFile.absolutePath
            }

            val artworkUrl = resolveArtworkUrl(entity) ?: return@withContext null

            val request = Request.Builder().url(artworkUrl).build()
            val response = okHttpClient.newCall(request).execute()

            if (!response.isSuccessful) return@withContext null

            response.body?.byteStream()?.use { input ->
                artworkFile.outputStream().use { out ->
                    input.copyTo(out)
                }
            }

            if (artworkFile.length() > 0) artworkFile.absolutePath else null
        } catch (e: Exception) {
            Timber.w(e, "Artwork download failed for ${entity.providerSongId}")
            null
        }
    }

    /**
     * Verifies that a cached file exists on disk and has the expected size.
     */
    fun verifyFileIntegrity(filePath: String, expectedSize: Long): Boolean {
        if (filePath.isBlank()) return false
        val file = File(filePath)
        return file.exists() && file.length() == expectedSize && file.length() > 0
    }

    // ─── Private helpers ──────────────────────────────────────────

    private suspend fun resolveStreamUrl(entity: CachedSongEntity): String? {
        return when (entity.sourceType) {
            SourceType.NAVIDROME -> navidromeRepository.getStreamUrl(entity.providerSongId)
            SourceType.JELLYFIN -> jellyfinRepository.getStreamUrl(entity.providerSongId)
            else -> null
        }
    }

    private suspend fun resolveArtworkUrl(entity: CachedSongEntity): String? {
        return when (entity.sourceType) {
            SourceType.NAVIDROME -> {
                // Look up the Navidrome song entity to get the coverArtId
                val navidromeSong = navidromeDao.getSongByNavidromeId(entity.providerSongId)
                if (navidromeSong != null) {
                    navidromeRepository.getCoverArtUrl(navidromeSong.coverArtId)
                } else {
                    // Fallback: try using the provider song ID as cover art ID
                    navidromeRepository.getCoverArtUrl(entity.providerSongId)
                }
            }
            SourceType.JELLYFIN -> {
                jellyfinRepository.getImageUrl(entity.providerSongId)
            }
            else -> null
        }
    }
}

class DownloadException(message: String, cause: Throwable? = null) : Exception(message, cause)
