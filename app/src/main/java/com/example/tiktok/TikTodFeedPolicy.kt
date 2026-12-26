package com.example.tiktok

import com.example.data.model.MediaItem
import com.example.data.model.MediaSourceClassifier
import java.net.URI
import java.net.URLDecoder

/** Feed policy: configured Drive and Telegram photos/videos, randomized without repetition inside one cycle. */
internal object TikTodFeedPolicy {
    private const val NULL_FILE_ID = "\u0000"
    private val driveFileIdCache = object : LinkedHashMap<String, String>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 4096
    }
    private val driveHosts = setOf(
        "drive.google.com",
        "docs.google.com",
        "drive.usercontent.google.com",
        "drive.googleusercontent.com",
        "lh3.googleusercontent.com"
    )
    fun isTelegramMedia(item: MediaItem, telegramPlaylistIds: Set<String> = emptySet()): Boolean =
        item.playlistId in telegramPlaylistIds ||
            item.sourceType.startsWith("TELEGRAM", ignoreCase = true)

    fun isDriveMedia(item: MediaItem, drivePlaylistIds: Set<String> = emptySet()): Boolean =
        MediaSourceClassifier.isDriveMedia(item, drivePlaylistIds)

    /** Shared feed includes only configured Drive/Telegram media and supports both photos and videos. */
    fun eligible(
        items: List<MediaItem>,
        profileId: String,
        drivePlaylistIds: Set<String>,
        telegramPlaylistIds: Set<String> = emptySet()
    ): List<MediaItem> =
        items.asSequence()
            .filter { it.profileId == profileId }
            .filter {
                (it.playlistId in telegramPlaylistIds && isTelegramMedia(it, telegramPlaylistIds)) ||
                    isDriveMedia(it, drivePlaylistIds)
            }
            .filter { it.type.equals("VIDEO", true) || it.type.equals("PHOTO", true) }
            .filter { it.availabilityStatus.equals("AVAILABLE", true) }
            .distinctBy { it.id }
            .toList()

    /** Telegram profile content is derived only from the playlist's own cached catalog rows. */
    fun forTelegramPlaylist(items: List<MediaItem>, playlistId: String): List<MediaItem> =
        if (playlistId.isBlank()) emptyList() else items.asSequence()
            .filter { it.playlistId == playlistId && it.sourceType.startsWith("TELEGRAM", true) }
            .filter { it.type.equals("VIDEO", true) || it.type.equals("PHOTO", true) }
            .filter { it.availabilityStatus.equals("AVAILABLE", true) }
            .distinctBy { it.id }
            .toList()

    /**
     * Drive media is keyed by its actual file ID so two imported rows pointing to
     * the same Drive file cannot be assigned to different Avatars.
     */
    fun assignmentKey(item: MediaItem): String {
        // Telegram message identity is already unique; parsing its URLs cannot produce a Drive key.
        if (item.sourceType.startsWith("TELEGRAM", ignoreCase = true)) return item.id
        val driveId = listOf(item.url, item.sourceUrl, item.thumbnailUrl)
            .firstNotNullOfOrNull(::googleDriveFileId)
        return driveId?.let { "drive:$it" } ?: item.id
    }

    fun assignmentOwner(item: MediaItem, assignments: Map<String, String>): String? =
        assignments[assignmentKey(item)] ?: assignments[item.id]

    /** Counts unique Drive media per Avatar; every requested Avatar is returned, including empty ones. */
    fun avatarVideoCounts(
        items: List<MediaItem>,
        assignments: Map<String, String>,
        avatarIds: Collection<String>
    ): Map<String, Int> {
        val uniqueVideos = items.distinctBy(::assignmentKey)
        return avatarIds.associateWith { avatarId ->
            uniqueVideos.count { isDriveMedia(it) && assignmentOwner(it, assignments) == avatarId }
        }
    }

    private fun googleDriveFileId(rawUrl: String): String? {
        if (rawUrl.isBlank()) return null
        val normalized = rawUrl.trim()
        synchronized(driveFileIdCache) {
            driveFileIdCache[normalized]?.let { return it.takeUnless { cached -> cached == NULL_FILE_ID } }
        }
        val result = runCatching {
            val uri = URI(normalized)
            val host = uri.host?.lowercase().orEmpty()
            if (host !in driveHosts) return@runCatching null
            val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
            val markers = setOf("folders", "d", "document", "spreadsheets", "presentation")
            val markerIndex = segments.indexOfFirst { it in markers }
            if (markerIndex >= 0 && markerIndex + 1 < segments.size) {
                segments[markerIndex + 1].substringBefore("=").takeIf(String::isNotBlank)
            } else {
                val idValue = uri.rawQuery.orEmpty().split('&')
                    .firstOrNull { it.substringBefore('=') == "id" }
                    ?.substringAfter('=', "")
                    ?.takeIf(String::isNotBlank)
                idValue?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            }
        }.getOrNull()
        synchronized(driveFileIdCache) {
            driveFileIdCache[normalized] = result ?: NULL_FILE_ID
        }
        return result
    }

    /** A Mau Mu feed is restricted to the single selected avatar, including page-two JJ avatars. */
    fun forAvatar(items: List<MediaItem>, assignments: Map<String, String>, avatarId: String): List<MediaItem> =
        if (avatarId.isBlank()) emptyList() else items.filter { isDriveMedia(it) && assignmentOwner(it, assignments) == avatarId }

    /** Stable IDs for every Avatar shown on page two (the Jedag Jedug Avatar page). */
    val pageTwoAvatarIds: List<String> = listOf(
        "p2:balqyz",
        "p2:bhochilsd",
        "p2:lhojte-khristain",
        "p2:rawina",
        "p2:manda-amoy",
        "p2:via-puten",
        "p2:mom-sky",
        "p2:ayu"
    )

    /** Jedag Jedug aggregates assigned Drive videos from every page-two Avatar. */
    fun jedagJedug(
        items: List<MediaItem>,
        assignments: Map<String, String>,
        avatarIds: Collection<String>,
        profileId: String,
        drivePlaylistIds: Set<String> = emptySet()
    ): List<MediaItem> =
        if (avatarIds.isEmpty() || profileId.isBlank()) emptyList() else items.asSequence()
            .filter { it.profileId == profileId }
            .filter { isDriveMedia(it, drivePlaylistIds) }
            .filter { it.type.equals("VIDEO", true) }
            .filter { it.availabilityStatus.equals("AVAILABLE", true) }
            .filter { owner -> assignmentOwner(owner, assignments)?.let { it in avatarIds } == true }
            .distinctBy(::assignmentKey)
            .toList()

    fun newCycle(items: List<MediaItem>, previousFirstId: String? = null, random: kotlin.random.Random = kotlin.random.Random.Default): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        val shuffled = items.shuffled(random)
        if (shuffled.size > 1 && shuffled.first().id == previousFirstId) {
            return shuffled.drop(1) + shuffled.first()
        }
        return shuffled
    }

    /** New items are prioritized at session start, while the previous session's last item is avoided. */
    fun sessionStartOrder(
        items: List<MediaItem>,
        pendingNewIds: Set<String>,
        previousVideoId: String?,
        random: kotlin.random.Random = kotlin.random.Random.Default
    ): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        val fresh = items.filter { it.id in pendingNewIds }.shuffled(random).toMutableList()
        val regular = items.filterNot { it.id in pendingNewIds }.shuffled(random).toMutableList()
        val priority = if (fresh.isNotEmpty()) fresh else regular
        if (priority.size > 1 && priority.first().id == previousVideoId) {
            val alternative = priority.indexOfFirst { it.id != previousVideoId }
            if (alternative > 0) {
                val first = priority[0]
                priority[0] = priority[alternative]
                priority[alternative] = first
            }
        } else if (priority.size == 1 && priority.first().id == previousVideoId && regular.isNotEmpty()) {
            val alternative = regular.firstOrNull { it.id != previousVideoId }
            if (alternative != null) {
                return listOf(alternative) + priority + regular.filterNot { it.id == alternative.id }
            }
        }
        return fresh + regular
    }

    /** Merge a refreshed feed without dropping the item currently being viewed. */
    fun mergeQueuePreservingCurrent(
        current: List<MediaItem>,
        target: List<MediaItem>,
        currentId: String?,
        pendingId: String?
    ): Triple<List<MediaItem>, Int, Int> {
        val targetIds = target.mapTo(hashSetOf()) { it.id }
        val existingIds = current.mapTo(HashSet(current.size)) { it.id }
        val updated = buildList(current.size + target.size) {
            current.forEach { item -> if (item.id in targetIds || item.id == currentId) add(item) }
            target.forEach { item -> if (item.id !in existingIds) add(item) }
        }
        val requested = pendingId?.let { id -> updated.indexOfFirst { it.id == id } } ?: -1
        val retained = currentId?.let { id -> updated.indexOfFirst { it.id == id } } ?: -1
        return Triple(updated, requested, retained)
    }

    fun appendNewItems(current: List<MediaItem>, discovered: List<MediaItem>, playedIds: Set<String>): List<MediaItem> {
        val known = (current.map { it.id } + playedIds).toHashSet()
        return discovered.filter { it.id !in known } + current
    }
}
