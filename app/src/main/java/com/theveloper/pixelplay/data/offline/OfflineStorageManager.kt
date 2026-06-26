package com.theveloper.pixelplay.data.offline

import android.content.Context
import com.theveloper.pixelplay.data.database.CachedSongEntity
import com.theveloper.pixelplay.data.database.SourceType
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the file system layout for the offline cache.
 *
 * Storage is under `{context.filesDir}/offline_cache/` — app-private external
 * storage that requires no special permissions and is cleaned on uninstall.
 *
 * Directory layout:
 * ```
 * offline_cache/
 *   audio/
 *     navidrome/
 *     jellyfin/
 *   artwork/
 * ```
 */
@Singleton
class OfflineStorageManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val CACHE_ROOT = "offline_cache"
        private const val AUDIO_DIR = "audio"
        private const val ARTWORK_DIR = "artwork"

        /** Default quota: 2 GB */
        const val DEFAULT_QUOTA_BYTES = 2L * 1024 * 1024 * 1024
        /** Minimum quota: 256 MB */
        const val MIN_QUOTA_BYTES = 256L * 1024 * 1024
        /** Maximum quota: 20 GB */
        const val MAX_QUOTA_BYTES = 20L * 1024 * 1024 * 1024

        /** Characters to strip from file names */
        private val SANITIZE_REGEX = Regex("[/\\\\:*?\"<>|]")
    }

    // ── Directory accessors ──────────────────────────────────────

    /** Root cache directory (created on first access). */
    val cacheRoot: File
        get() = File(context.filesDir, CACHE_ROOT).also { it.mkdirs() }

    /** Returns the audio directory for a given source type. */
    fun getAudioDir(sourceType: Int): File {
        return File(cacheRoot, "$AUDIO_DIR/${sourceTypeToDir(sourceType)}").also { it.mkdirs() }
    }

    /** Returns the artwork cache directory. */
    fun getArtworkDir(): File {
        return File(cacheRoot, ARTWORK_DIR).also { it.mkdirs() }
    }

    // ── File name generation ─────────────────────────────────────

    /**
     * Generates a unique, sanitized file name for a cached song.
     *
     * Format: `{providerSongId}_{sanitizedTitle}.{extension}`
     */
    fun generateAudioFileName(entity: CachedSongEntity): String {
        val extension = resolveExtension(entity.mimeType)
        val sanitizedTitle = entity.title.replace(SANITIZE_REGEX, "_")
            .take(100) // Reasonable max length
        return "${entity.providerSongId}_${sanitizedTitle}.$extension"
    }

    /**
     * Returns the target [File] for a given audio file name within the provider's directory.
     */
    fun getAudioFile(sourceType: Int, fileName: String): File =
        File(getAudioDir(sourceType), fileName)

    /**
     * Returns the target artwork [File] for a given provider song ID.
     */
    fun getArtworkFile(providerSongId: String): File =
        File(getArtworkDir(), "art_${providerSongId}.jpg")

    // ── File operations ──────────────────────────────────────────

    /** Deletes a single file by path. Returns true if deleted or already absent. */
    fun deleteFile(filePath: String): Boolean {
        val file = File(filePath)
        return !file.exists() || file.delete()
    }

    /** Deletes the partial download file (`.partial` suffix) for an audio file. */
    fun deletePartialFile(audioFile: File): Boolean {
        val partial = File("${audioFile.absolutePath}.partial")
        return !partial.exists() || partial.delete()
    }

    /** Returns the total size of the entire cache directory in bytes. */
    fun getCacheSize(): Long {
        return cacheRoot.walkTopDown().sumOf { file ->
            if (file.isFile) file.length() else 0L
        }
    }

    /** Deletes all cached files recursively. */
    fun clearAllCachedFiles() {
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs() // Recreate empty root
    }

    /** Deletes all audio files for a specific source type. */
    fun clearSourceFiles(sourceType: Int) {
        getAudioDir(sourceType).deleteRecursively()
        getAudioDir(sourceType).mkdirs()
    }

    // ── Private helpers ──────────────────────────────────────────

    private fun sourceTypeToDir(sourceType: Int): String = when (sourceType) {
        SourceType.NAVIDROME -> "navidrome"
        SourceType.JELLYFIN -> "jellyfin"
        else -> "unknown"
    }

    /**
     * Resolves the file extension from a MIME type string.
     *
     * Falls back to "mp3" for unrecognized or null MIME types.
     */
    private fun resolveExtension(mimeType: String?): String {
        if (mimeType == null) return "mp3"
        return when {
            "flac" in mimeType -> "flac"
            "opus" in mimeType -> "opus"
            "ogg" in mimeType -> "ogg"
            "wav" in mimeType || "wave" in mimeType -> "wav"
            "aac" in mimeType -> "aac"
            "m4a" in mimeType || "mp4" in mimeType -> "m4a"
            "wma" in mimeType -> "wma"
            "alac" in mimeType -> "m4a"
            "aiff" in mimeType -> "aiff"
            else -> "mp3"
        }
    }
}
