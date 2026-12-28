package com.example.tiktok

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Author identity is snapshotted so comments remain attributed after profile changes. */
internal data class TikTodComment(
    val text: String,
    val authorProfileId: String,
    val authorName: String,
    val authorAvatar: String
)

internal data class TikTodStoredPlaybackSession(
    val category: Int,
    val avatarId: String,
    val telegramPlaylistId: String?,
    val mediaId: String,
    val positionMs: Long,
    val queueIds: List<String>
)

/** Stable key used to merge imported comments without duplicating existing entries. */
private fun tikTodCommentSignature(value: Any?): String? {
    if (value is JSONObject) {
        val commentText = value.optString("text").trim()
        if (commentText.isBlank()) return null
        return listOf(
            commentText,
            value.optString("authorProfileId"),
            value.optString("authorName"),
            value.optString("authorAvatar")
        ).joinToString("\u001f")
    }
    if (value is String) {
        val commentText = value.trim()
        if (commentText.isNotBlank()) return "$commentText\u001f\u001f\u001f"
    }
    return null
}

/** TikTod engagement and preferences are deliberately device-local. */
internal class TikTodLocalStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)

    fun likeCount(mediaId: String): Int = prefs.getInt("likes:$mediaId", 0)
    fun addLike(mediaId: String): Int = (likeCount(mediaId) + 1).also {
        prefs.edit().putInt("likes:$mediaId", it).apply()
    }
    fun viewCount(mediaId: String): Int = prefs.getInt("views:$mediaId", 0)
    fun addView(mediaId: String): Int = (viewCount(mediaId) + 1).also {
        prefs.edit().putInt("views:$mediaId", it).apply()
    }

    fun exportMediaEngagement(mediaIds: Set<String>): JSONArray = JSONArray().apply {
        mediaIds.forEach { mediaId ->
            if (mediaId.isBlank()) return@forEach
            val entry = JSONObject().apply {
                put("mediaId", mediaId)
                if (prefs.contains("likes:$mediaId")) put("likes", likeCount(mediaId))
                if (prefs.contains("views:$mediaId")) put("views", viewCount(mediaId))
                prefs.getString("comments:$mediaId", null)?.let { raw ->
                    runCatching { put("comments", JSONArray(raw)) }
                }
            }
            if (entry.length() > 1) put(entry)
        }
    }

    fun importMediaEngagement(payload: JSONArray, mediaIdMapping: Map<String, String>) {
        val editor = prefs.edit()
        for (index in 0 until payload.length()) {
            val entry = payload.optJSONObject(index) ?: continue
            val sourceId = entry.optString("mediaId")
            val targetId = mediaIdMapping[sourceId] ?: continue
            if (entry.has("likes")) {
                editor.putInt("likes:$targetId", maxOf(likeCount(targetId), entry.optInt("likes").coerceAtLeast(0)))
            }
            if (entry.has("views")) {
                editor.putInt("views:$targetId", maxOf(viewCount(targetId), entry.optInt("views").coerceAtLeast(0)))
            }
            val incomingComments = entry.optJSONArray("comments")
            if (incomingComments != null) {
                val storedComments = prefs.getString("comments:$targetId", "[]") ?: "[]"
                val mergedComments = runCatching { JSONArray(storedComments) }
                    .getOrElse { JSONArray() }
                val existingSignatures = HashSet<String>()
                for (commentIndex in 0 until mergedComments.length()) {
                    val signature = tikTodCommentSignature(mergedComments.opt(commentIndex))
                    if (signature != null) existingSignatures.add(signature)
                }
                for (commentIndex in 0 until incomingComments.length()) {
                    val comment = incomingComments.opt(commentIndex)
                    val signature = tikTodCommentSignature(comment) ?: continue
                    if (existingSignatures.add(signature)) mergedComments.put(comment)
                }
                editor.putString("comments:$targetId", mergedComments.toString())
            }
        }
        editor.apply()
    }

    /** Keep a bounded, newest-first watch history for each profile and TikTod collection. */
    fun markRecentlyWatched(profileId: String, collectionKey: String, mediaId: String, watchedAt: Long = System.currentTimeMillis()) {
        if (profileId.isBlank() || collectionKey.isBlank() || mediaId.isBlank()) return
        val key = "recently_watched:$profileId:$collectionKey"
        val history = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }
            .getOrElse { JSONObject() }
        history.put(mediaId, watchedAt.coerceAtLeast(1L))
        val ordered = buildList {
            val keys = history.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                add(id to history.optLong(id, 0L))
            }
        }.sortedByDescending { it.second }.take(200)
        val trimmed = JSONObject().apply { ordered.forEach { (id, time) -> put(id, time) } }
        prefs.edit().putString(key, trimmed.toString()).apply()
    }

    fun recentlyWatchedIds(profileId: String, collectionKey: String): List<String> {
        if (profileId.isBlank() || collectionKey.isBlank()) return emptyList()
        val key = "recently_watched:$profileId:$collectionKey"
        return runCatching {
            val history = JSONObject(prefs.getString(key, "{}") ?: "{}")
            buildList {
                val keys = history.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val timestamp = history.optLong(id, 0L)
                    if (id.isNotBlank() && timestamp > 0L) add(id to timestamp)
                }
            }.sortedByDescending { it.second }.map { it.first }
        }.getOrDefault(emptyList())
    }
    private fun stringSet(key: String): Set<String> = prefs.getStringSet(key, emptySet())?.toSet().orEmpty()

    fun lastVideoId(profileId: String): String? =
        prefs.getString("last_video:$profileId", null)?.takeIf(String::isNotBlank)

    /** Video-to-avatar ownership is stored locally per NSiO profile. Each video has at most one owner. */
    fun avatarAssignments(profileId: String): Map<String, String> {
        val key = "avatar_assignments:$profileId"
        val raw = prefs.getString(key, null) ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            buildMap {
                val keys = json.keys()
                while (keys.hasNext()) {
                    val mediaId = keys.next()
                    val avatarId = json.optString(mediaId)
                    if (mediaId.isNotBlank() && avatarId.isNotBlank()) put(mediaId, avatarId)
                }
            }
        } catch (_: Exception) {
            // Keep the original bytes before any later assignment write can replace the
            // malformed preference. This makes corruption diagnosable and recoverable.
            val backupKey = "avatar_assignments_corrupt_backup:$profileId"
            if (!prefs.contains(backupKey)) {
                prefs.edit().putString(backupKey, raw).apply()
            }
            emptyMap()
        }
    }

    fun corruptAvatarAssignmentsBackup(profileId: String): String? =
        prefs.getString("avatar_assignments_corrupt_backup:$profileId", null)

    fun assignVideos(
        profileId: String,
        mediaIds: Collection<String>,
        avatarId: String,
        forceReassignment: Boolean = false
    ) {
        val json = JSONObject().apply {
            avatarAssignments(profileId).forEach { (mediaId, ownerId) -> put(mediaId, ownerId) }
        }
        mediaIds.filter(String::isNotBlank).forEach { mediaId ->
            if (avatarId.isBlank()) {
                json.remove(mediaId)
            } else {
                val currentOwner = json.optString(mediaId)
                // Never silently move a video from one Avatar to another.
                if (forceReassignment || !json.has(mediaId) || currentOwner == avatarId) json.put(mediaId, avatarId)
            }
        }
        prefs.edit().putString("avatar_assignments:$profileId", json.toString()).apply()
    }

    fun selectedAvatar(profileId: String): String =
        prefs.getString("selected_avatar:$profileId", "p1:balqyz")
            ?.takeIf(String::isNotBlank) ?: "p1:balqyz"

    fun setSelectedAvatar(profileId: String, avatarId: String) {
        if (avatarId.isNotBlank()) {
            prefs.edit().putString("selected_avatar:$profileId", avatarId).apply()
        }
    }

    fun selectedAvatarSource(profileId: String, avatarId: String): String? =
        prefs.getString("avatar_source:$profileId:$avatarId", null)
            ?.takeIf { it == "DRIVE" || it == "TELEGRAM" }

    fun setSelectedAvatarSource(profileId: String, avatarId: String, source: String) {
        if (avatarId.isBlank() || source !in setOf("DRIVE", "TELEGRAM")) return
        prefs.edit().putString("avatar_source:$profileId:$avatarId", source).apply()
    }

    fun selectedAvatarTelegramPlaylistId(profileId: String, avatarId: String): String? =
        prefs.getString("avatar_telegram_playlist:$profileId:$avatarId", null)
            ?.takeIf(String::isNotBlank)

    fun setSelectedAvatarTelegramPlaylistId(profileId: String, avatarId: String, playlistId: String?) {
        if (avatarId.isBlank()) return
        val editor = prefs.edit()
        if (playlistId.isNullOrBlank()) {
            editor.remove("avatar_telegram_playlist:$profileId:$avatarId")
        } else {
            editor.putString("avatar_telegram_playlist:$profileId:$avatarId", playlistId)
        }
        editor.apply()
    }

    fun selectedAvatarTelegramPlaylistUrl(profileId: String, avatarId: String): String? =
        prefs.getString("avatar_telegram_playlist_url:$profileId:$avatarId", null)
            ?.takeIf(String::isNotBlank)

    fun jedagJedugPlaylistIds(profileId: String): Set<String> =
        stringSet("jedag_jedug_playlists:$profileId")

    fun setJedagJedugPlaylistIds(profileId: String, playlistIds: Set<String>) {
        prefs.edit().putStringSet(
            "jedag_jedug_playlists:$profileId",
            playlistIds.filter(String::isNotBlank).toSet()
        ).apply()
    }

    fun setSelectedAvatarTelegramPlaylistUrl(profileId: String, avatarId: String, url: String?) {
        if (avatarId.isBlank()) return
        val editor = prefs.edit()
        if (url.isNullOrBlank()) {
            editor.remove("avatar_telegram_playlist_url:$profileId:$avatarId")
        } else {
            editor.putString("avatar_telegram_playlist_url:$profileId:$avatarId", url.trim())
        }
        editor.apply()
    }

    /** Export profile feed preferences without any Telegram account or playlist references. */
    fun exportProfilePreferences(profileId: String, ownedMediaIds: Set<String> = emptySet()): JSONObject {
        val mediaIds = buildSet {
            stringSet("known_videos:$profileId").forEach(::add)
            stringSet("new_videos:$profileId").forEach(::add)
            ownedMediaIds.forEach(::add)
            lastVideoId(profileId)?.let(::add)
            avatarAssignments(profileId).keys.forEach(::add)
        }
        val portableSession = portablePlaybackSessionJson(profileId, ownedMediaIds)
        return JSONObject()
            .put("selectedAvatar", selectedAvatar(profileId))
            .put("lastVideoId", lastVideoId(profileId).orEmpty())
            .put("playbackSpeed", speed(profileId).toDouble())
            .put("playbackQuality", quality(profileId))
            .put("knownVideos", JSONArray(stringSet("known_videos:$profileId").sorted()))
            .put("newVideos", JSONArray(stringSet("new_videos:$profileId").sorted()))
            .put("avatarSources", exportAvatarSources(profileId))
            .put("jedagJedugPlaylistIds", JSONArray(jedagJedugPlaylistIds(profileId).sorted()))
            .put("recentlyWatched", exportRecentlyWatched(profileId, mediaIds))
            .apply {
                if (portableSession != null) put("playbackSession", portableSession)
            }
    }

    private fun exportAvatarSources(profileId: String): JSONObject {
        val result = JSONObject()
        val prefix = "avatar_source:$profileId:"
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(prefix) && value == "DRIVE") result.put(key.removePrefix(prefix), "DRIVE")
        }
        return result
    }

    private fun exportRecentlyWatched(profileId: String, mediaIds: Set<String>): JSONArray {
        val result = JSONArray()
        val prefix = "recently_watched:$profileId:"
        prefs.all.forEach { (key, raw) ->
            if (!key.startsWith(prefix) || raw !is String) return@forEach
            val collection = key.removePrefix(prefix)
            val history = runCatching { JSONObject(raw) }.getOrNull() ?: return@forEach
            val videos = JSONArray()
            val ids = history.keys()
            while (ids.hasNext()) {
                val id = ids.next()
                val timestamp = history.optLong(id, 0L)
                if (id in mediaIds && timestamp > 0L) videos.put(JSONObject().put("mediaId", id).put("watchedAt", timestamp))
            }
            if (videos.length() > 0) result.put(JSONObject().put("collectionKey", collection).put("videos", videos))
        }
        return result
    }

    /** Serializes a playback session that only references media in the exported catalog. */
    private fun portablePlaybackSessionJson(profileId: String, ownedMediaIds: Set<String>): JSONObject? {
        val session = playbackSession(profileId) ?: return null
        if (!session.telegramPlaylistId.isNullOrBlank()) return null
        if (session.mediaId !in ownedMediaIds) return null
        if (!session.queueIds.all { it in ownedMediaIds }) return null
        return JSONObject()
            .put("category", session.category)
            .put("avatarId", session.avatarId)
            .put("mediaId", session.mediaId)
            .put("positionMs", session.positionMs)
            .put("queueIds", JSONArray(session.queueIds))
    }

    /** Restore portable feed state after source media and playlist IDs have been mapped. */
    fun importProfilePreferences(
        profileId: String,
        payload: JSONObject,
        mediaIdMapping: Map<String, String>,
        playlistIdMapping: Map<String, String> = emptyMap(),
        restoreAvatarSelection: Boolean = true
    ) {
        if (restoreAvatarSelection) {
            payload.optString("selectedAvatar").takeIf(String::isNotBlank)?.let {
                setSelectedAvatar(profileId, it)
            }
            if (payload.has("playbackSpeed")) setSpeed(profileId, payload.optDouble("playbackSpeed", 1.0).toFloat())
            payload.optString("playbackQuality").takeIf(String::isNotBlank)?.let {
                setQuality(profileId, it)
            }
        }
        val knownKey = "known_videos:$profileId"
        val newKey = "new_videos:$profileId"
        val known = stringSet(knownKey) + mappedIds(payload.optJSONArray("knownVideos"), mediaIdMapping)
        val pending = (stringSet(newKey) + mappedIds(payload.optJSONArray("newVideos"), mediaIdMapping)).intersect(known)
        val editor = prefs.edit()
            .putStringSet(knownKey, known)
            .putStringSet(newKey, pending)
        val sourceLast = payload.optString("lastVideoId")
        if (restoreAvatarSelection || lastVideoId(profileId).isNullOrBlank()) {
            mediaIdMapping[sourceLast]?.let { editor.putString("last_video:$profileId", it) }
        }
        editor.apply()

        // Telegram source bindings are deliberately never restored from portable backups.
        if (restoreAvatarSelection) {
            restoreAvatarSources(profileId, payload)
            restoreJedagJedugPlaylistIds(profileId, payload, playlistIdMapping)
            restorePlaybackSession(profileId, payload, mediaIdMapping)
        }
        restoreRecentlyWatched(profileId, payload, mediaIdMapping)
    }

    private fun mappedIds(source: JSONArray?, mediaIdMapping: Map<String, String>): Set<String> {
        if (source == null) return emptySet()
        return buildSet {
            for (index in 0 until source.length()) {
                val sourceId = source.optString(index).takeIf(String::isNotBlank) ?: continue
                mediaIdMapping[sourceId]?.let(::add)
            }
        }
    }

    private fun restoreAvatarSources(profileId: String, payload: JSONObject) {
        val sources = payload.optJSONObject("avatarSources") ?: return
        val keys = sources.keys()
        while (keys.hasNext()) {
            val avatarId = keys.next()
            if (sources.optString(avatarId) == "DRIVE") setSelectedAvatarSource(profileId, avatarId, "DRIVE")
        }
    }

    private fun restoreJedagJedugPlaylistIds(
        profileId: String,
        payload: JSONObject,
        playlistIdMapping: Map<String, String>
    ) {
        val sourceIds = payload.optJSONArray("jedagJedugPlaylistIds") ?: return
        val mapped = buildSet {
            for (index in 0 until sourceIds.length()) playlistIdMapping[sourceIds.optString(index)]?.let(::add)
        }
        setJedagJedugPlaylistIds(profileId, jedagJedugPlaylistIds(profileId) + mapped)
    }

    /** Restores a portable playback session after source media IDs have been mapped. */
    private fun restorePlaybackSession(
        profileId: String,
        payload: JSONObject,
        mediaIdMapping: Map<String, String>
    ) {
        val session = payload.optJSONObject("playbackSession") ?: return
        val targetMediaId = mediaIdMapping[session.optString("mediaId")]
        if (targetMediaId.isNullOrBlank()) return
        val sourceQueue = session.optJSONArray("queueIds") ?: return
        val mappedQueue = buildList {
            for (index in 0 until sourceQueue.length()) {
                val mapped = mediaIdMapping[sourceQueue.optString(index)]
                if (mapped != null) add(mapped)
            }
        }.distinct()
        if (mappedQueue.isEmpty()) return
        savePlaybackSession(
            profileId = profileId,
            category = session.optInt("category", -1),
            avatarId = session.optString("avatarId"),
            telegramPlaylistId = null,
            mediaId = targetMediaId,
            positionMs = session.optLong("positionMs", 0L),
            queueIds = mappedQueue
        )
    }

    private fun restoreRecentlyWatched(
        profileId: String,
        payload: JSONObject,
        mediaIdMapping: Map<String, String>
    ) {
        val histories = payload.optJSONArray("recentlyWatched") ?: return
        val editorHistory = prefs.edit()
        for (index in 0 until histories.length()) {
            val history = histories.optJSONObject(index) ?: continue
            val collection = history.optString("collectionKey").takeIf(String::isNotBlank) ?: continue
            val key = "recently_watched:$profileId:$collection"
            val merged = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrElse { JSONObject() }
            val videos = history.optJSONArray("videos") ?: continue
            for (videoIndex in 0 until videos.length()) {
                val video = videos.optJSONObject(videoIndex) ?: continue
                val targetId = mediaIdMapping[video.optString("mediaId")] ?: continue
                val timestamp = video.optLong("watchedAt", 0L)
                if (timestamp > 0L && timestamp >= merged.optLong(targetId, 0L)) merged.put(targetId, timestamp)
            }
            val bounded = JSONObject()
            buildList {
                val keys = merged.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    add(id to merged.optLong(id, 0L))
                }
            }.filter { it.second > 0L }
                .sortedByDescending { it.second }
                .take(200)
                .forEach { (id, timestamp) -> bounded.put(id, timestamp) }
            editorHistory.putString(key, bounded.toString())
        }
        editorHistory.apply()
    }

    /**
     * Tracks catalog membership separately from view counts. On first use, all
     * eligible items are considered new; later only newly discovered IDs are added.
     */
    fun syncEligibleVideos(profileId: String, eligibleIds: List<String>): Set<String> {
        val knownKey = "known_videos:$profileId"
        val pendingKey = "new_videos:$profileId"
        val current = eligibleIds.toSet()
        val known = stringSet(knownKey)
        val pending = stringSet(pendingKey).toMutableSet().apply {
            retainAll(current)
            addAll(current - known)
        }
        prefs.edit()
            .putStringSet(knownKey, current)
            .putStringSet(pendingKey, pending)
            .apply()
        return pending
    }

    fun markVideoStarted(profileId: String, mediaId: String) {
        val pendingKey = "new_videos:$profileId"
        val pending = stringSet(pendingKey).toMutableSet().apply { remove(mediaId) }
        prefs.edit()
            .putStringSet(pendingKey, pending)
            .putString("last_video:$profileId", mediaId)
            .apply()
    }

    /** Persist the exact feed order and active media so Android process recreation cannot reshuffle TikTod. */
    fun savePlaybackSession(
        profileId: String,
        category: Int,
        avatarId: String,
        telegramPlaylistId: String?,
        mediaId: String,
        positionMs: Long,
        queueIds: List<String>
    ) {
        if (profileId.isBlank() || avatarId.isBlank() || mediaId.isBlank()) return
        val snapshot = JSONObject().apply {
            put("category", category)
            put("avatarId", avatarId)
            put("telegramPlaylistId", telegramPlaylistId.orEmpty())
            put("mediaId", mediaId)
            put("positionMs", positionMs.coerceAtLeast(0L))
            put("queueIds", JSONArray().apply {
                queueIds.asSequence().filter(String::isNotBlank).distinct().take(5000).forEach(::put)
            })
            put("savedAt", System.currentTimeMillis())
        }
        prefs.edit().putString("playback_session:$profileId", snapshot.toString()).commit()
    }

    fun playbackSession(profileId: String): TikTodStoredPlaybackSession? {
        if (profileId.isBlank()) return null
        return runCatching {
            val json = JSONObject(prefs.getString("playback_session:$profileId", null) ?: return null)
            val ids = json.optJSONArray("queueIds") ?: JSONArray()
            TikTodStoredPlaybackSession(
                category = json.optInt("category", -1),
                avatarId = json.optString("avatarId"),
                telegramPlaylistId = json.optString("telegramPlaylistId").takeIf(String::isNotBlank),
                mediaId = json.optString("mediaId"),
                positionMs = json.optLong("positionMs", 0L).coerceAtLeast(0L),
                queueIds = buildList {
                    for (i in 0 until ids.length()) ids.optString(i).takeIf(String::isNotBlank)?.let(::add)
                }
            ).takeIf { it.mediaId.isNotBlank() && it.avatarId.isNotBlank() }
        }.getOrNull()
    }

    fun clearPlaybackSession(profileId: String) {
        if (profileId.isNotBlank()) prefs.edit().remove("playback_session:$profileId").apply()
    }

    fun speed(profileId: String): Float = prefs.getFloat(
        "speed:$profileId", prefs.getFloat("speed", 1f)
    ).coerceIn(0.5f, 8f)

    fun setSpeed(profileId: String, value: Float) {
        if (profileId.isNotBlank()) prefs.edit()
            .putFloat("speed:$profileId", value.coerceIn(0.5f, 8f))
            .apply()
    }

    fun quality(profileId: String): String =
        prefs.getString("quality:$profileId", prefs.getString("quality", "Original")) ?: "Original"

    fun setQuality(profileId: String, value: String) {
        if (profileId.isNotBlank()) prefs.edit().putString("quality:$profileId", value).apply()
    }

    fun comments(mediaId: String): List<TikTodComment> = runCatching {
        val array = JSONArray(prefs.getString("comments:$mediaId", "[]"))
        buildList {
            for (index in 0 until array.length()) {
                val value = array.opt(index)
                when (value) {
                    is JSONObject -> {
                        val text = value.optString("text").trim()
                        if (text.isNotBlank()) add(
                            TikTodComment(
                                text = text,
                                authorProfileId = value.optString("authorProfileId"),
                                authorName = value.optString("authorName").ifBlank { "Pengguna" },
                                authorAvatar = value.optString("authorAvatar")
                            )
                        )
                    }
                    is String -> value.trim().takeIf(String::isNotBlank)?.let {
                        // Backward compatibility for comments saved as plain JSON strings.
                        add(TikTodComment(it, "", "Pengguna lama", "👤"))
                    }
                }
            }
        }
    }.getOrDefault(emptyList())

    fun addComment(
        mediaId: String,
        comment: String,
        authorProfileId: String,
        authorName: String,
        authorAvatar: String
    ): List<TikTodComment> {
        val text = comment.trim().take(1000)
        if (text.isBlank()) return comments(mediaId)
        val next = comments(mediaId) + TikTodComment(
            text = text,
            authorProfileId = authorProfileId,
            authorName = authorName.ifBlank { "Pengguna" },
            authorAvatar = authorAvatar
        )
        val array = JSONArray().apply {
            next.forEach { entry ->
                put(JSONObject().apply {
                    put("text", entry.text)
                    put("authorProfileId", entry.authorProfileId)
                    put("authorName", entry.authorName)
                    put("authorAvatar", entry.authorAvatar)
                })
            }
        }
        prefs.edit().putString("comments:$mediaId", array.toString()).apply()
        return next
    }

    fun deleteComment(mediaId: String, index: Int): List<TikTodComment> {
        val next = comments(mediaId).toMutableList().also { if (index in it.indices) it.removeAt(index) }
        val array = JSONArray().apply {
            next.forEach { entry ->
                put(JSONObject().apply {
                    put("text", entry.text)
                    put("authorProfileId", entry.authorProfileId)
                    put("authorName", entry.authorName)
                    put("authorAvatar", entry.authorAvatar)
                })
            }
        }
        prefs.edit().putString("comments:$mediaId", array.toString()).apply()
        return next
    }
}
