package com.theveloper.pixelplay.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.theveloper.pixelplay.data.database.CachedSongEntity
import com.theveloper.pixelplay.data.database.SourceType
import com.theveloper.pixelplay.data.jellyfin.JellyfinRepository
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.navidrome.NavidromeRepository
import com.theveloper.pixelplay.data.offline.OfflineCacheManager
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for managing offline downloads from cloud providers.
 *
 * Provides observable UI state for:
 * - List of downloaded songs
 * - Active download count
 * - Storage usage vs. quota
 * - Provider connection status
 *
 * Exposes actions for downloading, cancelling, and deleting cached songs.
 */
@HiltViewModel
class DownloadViewModel @Inject constructor(
    private val offlineCacheManager: OfflineCacheManager,
    private val navidromeRepository: NavidromeRepository,
    private val jellyfinRepository: JellyfinRepository,
    private val userPreferencesRepository: UserPreferencesRepository
) : ViewModel() {

    data class DownloadUiState(
        val downloadedSongs: List<CachedSongEntity> = emptyList(),
        val activeDownloadCount: Int = 0,
        val totalCacheSize: Long = 0L,
        val cacheQuotaBytes: Long = OfflineCacheManager_Metadata.DEFAULT_QUOTA_BYTES,
        val isNavidromeConnected: Boolean = false,
        val isJellyfinConnected: Boolean = false
    )

    private val _uiState = MutableStateFlow(DownloadUiState())
    val uiState: StateFlow<DownloadUiState> = _uiState.asStateFlow()

    /** Map of "sourceType_providerSongId" → isCached, for per-song badge display. */
    private val _cachedStatus = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val cachedStatus: StateFlow<Map<String, Boolean>> = _cachedStatus.asStateFlow()

    /** Whether a batch download operation is in progress. */
    private val _isBatchDownloading = MutableStateFlow(false)
    val isBatchDownloading: StateFlow<Boolean> = _isBatchDownloading.asStateFlow()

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
                    cacheQuotaBytes = quotaMb.toLong() * 1024L * 1024L,
                    isNavidromeConnected = navidromeRepository.isLoggedInFlow.first(),
                    isJellyfinConnected = jellyfinRepository.isLoggedInFlow.first()
                )
            }.collect { _uiState.value = it }
        }
    }

    // ─── Actions ───────────────────────────────────────────────────

    /** Download a single song. */
    fun downloadSong(song: Song) {
        val sourceType = SourceType.fromContentUri(song.contentUriString)
        if (sourceType == SourceType.LOCAL) return

        val providerId = extractProviderId(song, sourceType) ?: return
        if (_cachedStatus.value[cacheKey(sourceType, providerId)] == true) return

        viewModelScope.launch {
            offlineCacheManager.enqueueDownload(song, sourceType)
            _cachedStatus.value = _cachedStatus.value + mapOf(cacheKey(sourceType, providerId) to false)
        }
    }

    /** Download all songs in a list (album, playlist, etc.). */
    fun downloadBatch(songs: List<Song>) {
        if (songs.isEmpty()) return
        val sourceType = SourceType.fromContentUri(songs.first().contentUriString)

        _isBatchDownloading.value = true
        viewModelScope.launch {
            val enqueued = offlineCacheManager.enqueueBatchDownload(songs, sourceType)
            _isBatchDownloading.value = false
            // Update cached status map
            songs.forEach { song ->
                val pid = extractProviderId(song, sourceType)
                if (pid != null) {
                    _cachedStatus.value = _cachedStatus.value + mapOf(cacheKey(sourceType, pid) to false)
                }
            }
        }
    }

    /** Delete a cached song. */
    fun deleteCachedSong(id: Long, filePath: String) {
        viewModelScope.launch {
            offlineCacheManager.deleteCachedSong(id, filePath)
        }
    }

    /** Cancel a specific pending download. */
    fun cancelDownload(song: Song) {
        val sourceType = SourceType.fromContentUri(song.contentUriString)
        val providerId = extractProviderId(song, sourceType) ?: return
        offlineCacheManager.cancelDownload(sourceType, providerId)
    }

    /** Cancel all downloads for a given provider. */
    fun cancelAllDownloads(sourceType: Int) {
        offlineCacheManager.cancelAllDownloads(sourceType)
    }

    /** Delete all cached songs for a given provider. */
    fun deleteAllForSource(sourceType: Int) {
        viewModelScope.launch {
            offlineCacheManager.deleteAllForSource(sourceType)
        }
    }

    /**
     * Check the cache status for a list of songs (e.g., to display download badges
     * on an album or playlist screen).
     *
     * Results are published to [cachedStatus] as a map of "sourceType_providerSongId" → isCached.
     */
    fun checkCacheStatus(songs: List<Song>) {
        viewModelScope.launch {
            songs.groupBy { SourceType.fromContentUri(it.contentUriString) }
                .forEach { (sourceType, group) ->
                    if (sourceType == SourceType.LOCAL) return@forEach
                    val providerIds = group.mapNotNull { extractProviderId(it, sourceType) }
                    if (providerIds.isEmpty()) return@forEach
                    val status = offlineCacheManager.getCachedStatusBatch(sourceType, providerIds)
                    val mapped = status.mapKeys { cacheKey(sourceType, it.key) }
                    _cachedStatus.value = _cachedStatus.value + mapped
                }
        }
    }

    /** Refresh the UI state (e.g., after returning from a different screen). */
    fun refresh() {
        viewModelScope.launch {
            val quota = userPreferencesRepository.offlineCacheQuotaMbFlow.first()
            _uiState.value = _uiState.value.copy(
                cacheQuotaBytes = quota.toLong() * 1024L * 1024L,
                isNavidromeConnected = navidromeRepository.isLoggedInFlow.first(),
                isJellyfinConnected = jellyfinRepository.isLoggedInFlow.first()
            )
        }
    }

    // ─── Private helpers ────────────────────────────────────────────

    private fun extractProviderId(song: Song, sourceType: Int): String? = when (sourceType) {
        SourceType.NAVIDROME -> song.navidromeId
        SourceType.JELLYFIN -> song.jellyfinId
        else -> null
    }

    private fun cacheKey(sourceType: Int, providerId: String): String =
        "${sourceType}_$providerId"

    /** Format bytes to a human-readable string. */
    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            if (bytes < 1024 * 1024) return "${bytes / 1024} KB"
            if (bytes < 1024 * 1024 * 1024) return "%.1f MB".format(bytes / (1024.0 * 1024))
            return "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        }
    }
}

/** Default values used by the ViewModel when preferences are not available. */
private object OfflineCacheManager_Metadata {
    const val DEFAULT_QUOTA_BYTES = 2L * 1024 * 1024 * 1024 // 2 GB
}
