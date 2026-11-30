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

    /** Export only feed preferences and discovery state belonging to one profile. */
    fun exportProfilePreferences(profileId: String): JSONObject = JSONObject().apply {
        put("selectedAvatar", selectedAvatar(profileId))
        put("lastVideoId", lastVideoId(profileId).orEmpty())
        put("knownVideos", JSONArray().apply {
            stringSet("known_videos:$profileId").sorted().forEach(::put)
        })
        put("newVideos", JSONArray().apply {
            stringSet("new_videos:$profileId").sorted().forEach(::put)
        })
        put("avatarSources", JSONObject().apply {
            val prefix = "avatar_source:$profileId:"
            prefs.all.forEach { (key, value) ->
                if (key.startsWith(prefix) && value is String && value in setOf("DRIVE", "TELEGRAM")) {
                    put(key.removePrefix(prefix), value)
                }
            }
        })
        put("avatarTelegramPlaylists", JSONObject().apply {
            val prefix = "avatar_telegram_playlist:$profileId:"
            prefs.all.forEach { (key, value) ->
                if (key.startsWith(prefix) && value is String && value.isNotBlank()) {
                    put(key.removePrefix(prefix), value)
                }
            }
        })
        put("avatarTelegramPlaylistUrls", JSONObject().apply {
            val prefix = "avatar_telegram_playlist_url:$profileId:"
            prefs.all.forEach { (key, value) ->
                if (key.startsWith(prefix) && value is String && value.isNotBlank()) {
                    put(key.removePrefix(prefix), value)
                }
            }
        })
        put("jedagJedugPlaylistIds", JSONArray().apply {
            jedagJedugPlaylistIds(profileId).sorted().forEach(::put)
        })
    }

    /** Restore feed state after source media IDs have been mapped to recipient IDs. */
    fun importProfilePreferences(
        profileId: String,
        payload: JSONObject,
        mediaIdMapping: Map<String, String>,
        playlistIdMapping: Map<String, String> = emptyMap()
    ) {
        payload.optString("selectedAvatar").takeIf(String::isNotBlank)?.let {
            setSelectedAvatar(profileId, it)
        }
        fun mappedSet(name: String): Set<String> {
            val array = payload.optJSONArray(name) ?: return emptySet()
            return buildSet {
                for (index in 0 until array.length()) {
                    val sourceId = array.optString(index).takeIf(String::isNotBlank) ?: continue
                    mediaIdMapping[sourceId]?.let(::add)
                }
            }
        }
        val knownKey = "known_videos:$profileId"
        val newKey = "new_videos:$profileId"
        val known = stringSet(knownKey) + mappedSet("knownVideos")
        val pending = (stringSet(newKey) + mappedSet("newVideos")).intersect(known)
        val editor = prefs.edit()
            .putStringSet(knownKey, known)
            .putStringSet(newKey, pending)
        val sourceLast = payload.optString("lastVideoId")
        mediaIdMapping[sourceLast]?.let { editor.putString("last_video:$profileId", it) }
        editor.apply()

        payload.optJSONObject("avatarSources")?.let { sources ->
            val keys = sources.keys()
            while (keys.hasNext()) {
                val avatarId = keys.next()
                setSelectedAvatarSource(profileId, avatarId, sources.optString(avatarId))
            }
        }
        payload.optJSONObject("avatarTelegramPlaylists")?.let { playlists ->
            val keys = playlists.keys()
            while (keys.hasNext()) {
                val avatarId = keys.next()
                val sourcePlaylistId = playlists.optString(avatarId)
                val targetPlaylistId = playlistIdMapping[sourcePlaylistId] ?: sourcePlaylistId
                setSelectedAvatarTelegramPlaylistId(profileId, avatarId, targetPlaylistId)
            }
        }
        payload.optJSONObject("avatarTelegramPlaylistUrls")?.let { urls ->
            val keys = urls.keys()
            while (keys.hasNext()) {
                val avatarId = keys.next()
                setSelectedAvatarTelegramPlaylistUrl(profileId, avatarId, urls.optString(avatarId))
            }
        }
        payload.optJSONArray("jedagJedugPlaylistIds")?.let { sourceIds ->
            val mapped = buildSet {
                for (index in 0 until sourceIds.length()) {
                    val sourceId = sourceIds.optString(index)
                    playlistIdMapping[sourceId]?.let(::add)
                }
            }
            setJedagJedugPlaylistIds(profileId, jedagJedugPlaylistIds(profileId) + mapped)
        }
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

    fun speed(): Float = prefs.getFloat("speed", 1f).coerceIn(0.5f, 8f)
    fun setSpeed(value: Float) { prefs.edit().putFloat("speed", value.coerceIn(0.5f, 8f)).apply() }
    fun quality(): String = prefs.getString("quality", "Original") ?: "Original"
    fun setQuality(value: String) { prefs.edit().putString("quality", value).apply() }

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
