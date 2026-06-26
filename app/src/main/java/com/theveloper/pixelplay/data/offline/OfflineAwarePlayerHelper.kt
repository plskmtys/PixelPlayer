package com.theveloper.pixelplay.data.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.theveloper.pixelplay.data.database.SourceType
import com.theveloper.pixelplay.data.model.Song
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Helper that resolves the best playback URI for a song, considering:
 * 1. Offline cache (local file)
 * 2. Network stream (via proxy)
 * 3. Unavailable (offline + not cached)
 */
@Singleton
class OfflineAwarePlayerHelper @Inject constructor(
    @ApplicationContext private val context: Context,
    private val offlineCacheManager: OfflineCacheManager
) {
    /**
     * Returns true if the device has internet connectivity.
     */
    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * For a given song, returns the most appropriate playback URI:
     * - Cached file path if downloaded and verifiable on disk
     * - Original content URI if online (for proxied streaming)
     * - null if offline and not cached (song is unavailable)
     */
    suspend fun resolvePlaybackUri(song: Song): String? {
        val sourceType = SourceType.fromContentUri(song.contentUriString)
        if (sourceType == SourceType.LOCAL) {
            // Local MediaStore songs pass through unchanged
            return song.contentUriString
        }

        // Try offline cache first
        val providerId = extractProviderId(song, sourceType)
        if (providerId != null) {
            val cached = offlineCacheManager.getCachedSong(sourceType, providerId)
            if (cached != null) {
                val file = File(cached.filePath)
                if (file.exists() && file.canRead()) {
                    return cached.filePath
                }
            }
        }

        // Fall back to network stream
        return if (isOnline()) {
            song.contentUriString // Will be proxied via CloudStreamProxy
        } else {
            null // Offline and not cached
        }
    }

    /**
     * Returns true if the song can be played in the current state.
     */
    suspend fun canPlay(song: Song): Boolean {
        return resolvePlaybackUri(song) != null
    }

    private fun extractProviderId(song: Song, sourceType: Int): String? = when (sourceType) {
        SourceType.NAVIDROME -> song.navidromeId
        SourceType.JELLYFIN -> song.jellyfinId
        else -> null
    }
}
