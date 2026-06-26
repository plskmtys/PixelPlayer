package com.theveloper.pixelplay.presentation.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * A small badge icon indicating the download/cache status of a song.
 *
 * @param isCached True if the song is fully downloaded and available offline
 * @param isDownloading True if the song is currently being downloaded
 * @param isFailed True if the download failed
 * @param modifier Modifier for the badge
 */
@Composable
fun DownloadBadge(
    isCached: Boolean,
    isDownloading: Boolean = false,
    isFailed: Boolean = false,
    modifier: Modifier = Modifier
) {
    when {
        isCached -> {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = "Downloaded — available offline",
                tint = Color(0xFF4CAF50),
                modifier = modifier.size(18.dp)
            )
        }
        isDownloading -> {
            Icon(
                imageVector = Icons.Filled.Downloading,
                contentDescription = "Downloading...",
                tint = MaterialTheme.colorScheme.primary,
                modifier = modifier.size(18.dp)
            )
        }
        isFailed -> {
            Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = "Download failed",
                tint = MaterialTheme.colorScheme.error,
                modifier = modifier.size(18.dp)
            )
        }
        else -> {
            Icon(
                imageVector = Icons.Filled.CloudDownload,
                contentDescription = "Available for download",
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = modifier.size(18.dp)
            )
        }
    }
}
