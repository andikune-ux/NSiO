package com.example.data.model

import java.net.URI

/**
 * Centralized source identity rules for Google Drive catalogs.
 * URL classification is cached because feed recomposition can revisit the same catalog rows.
 */
object MediaSourceClassifier {
    private val googleDriveHosts = setOf(
        "drive.google.com",
        "docs.google.com",
        "drive.usercontent.google.com",
        "drive.googleusercontent.com"
    )
    private val driveUrlCache = object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > 2048
    }

    fun isGoogleDriveUrl(rawUrl: String): Boolean {
        if (rawUrl.isBlank()) return false
        val normalized = rawUrl.trim()
        synchronized(driveUrlCache) {
            driveUrlCache[normalized]?.let { return it }
        }
        val isDrive = runCatching { URI(normalized).host?.lowercase().orEmpty() in googleDriveHosts }
            .getOrDefault(false)
        synchronized(driveUrlCache) { driveUrlCache[normalized] = isDrive }
        return isDrive
    }

    fun isDriveMedia(item: MediaItem, drivePlaylistIds: Set<String> = emptySet()): Boolean {
        // Telegram catalog entries are never Drive media. Avoid parsing their message URLs.
        if (item.sourceType.startsWith("TELEGRAM", ignoreCase = true)) return false
        return item.sourceType.equals("DRIVE", ignoreCase = true) ||
            item.playlistId in drivePlaylistIds ||
            item.category.contains("Google Drive", ignoreCase = true) ||
            isGoogleDriveUrl(item.url) ||
            isGoogleDriveUrl(item.sourceUrl)
    }
}
