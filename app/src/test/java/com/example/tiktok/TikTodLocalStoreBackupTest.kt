package com.example.tiktok

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
class TikTodLocalStoreBackupTest {
    private lateinit var store: TikTodLocalStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)
            .edit().clear().commit()
        store = TikTodLocalStore(context)
    }

    @Test
    fun profileExportNeverContainsTelegramAvatarBindings() {
        store.setSelectedAvatarSource("profile-a", "p1:balqyz", "TELEGRAM")
        store.setSelectedAvatarSource("profile-a", "p2:via", "DRIVE")
        store.setSelectedAvatarTelegramPlaylistId("profile-a", "p1:balqyz", "telegram-playlist-id")
        store.setSelectedAvatarTelegramPlaylistUrl("profile-a", "p1:balqyz", "https://t.me/example")
        store.setJedagJedugPlaylistIds("profile-a", setOf("drive-playlist-id"))

        val backup = store.exportProfilePreferences("profile-a", setOf("media-a"))
        val sources = backup.getJSONObject("avatarSources")

        assertEquals("DRIVE", sources.getString("p2:via"))
        assertFalse(sources.has("p1:balqyz"))
        assertFalse(backup.has("avatarTelegramPlaylists"))
        assertFalse(backup.has("avatarTelegramPlaylistUrls"))
        assertFalse(backup.toString().contains("telegram-playlist-id"))
        assertFalse(backup.toString().contains("https://t.me/"))
    }

    @Test
    fun crossProfileRestoreDoesNotReplaceRecipientAvatarOrTelegramSource() {
        store.setSelectedAvatar("recipient", "p1:balqyz")
        store.setSelectedAvatarSource("recipient", "p1:balqyz", "TELEGRAM")
        store.markVideoStarted("recipient", "recipient-last")
        val backup = JSONObject().apply {
            put("selectedAvatar", "p2:via")
            put("lastVideoId", "source-last")
            put("avatarSources", JSONObject().put("p1:balqyz", "DRIVE"))
            put("avatarTelegramPlaylists", JSONObject().put("p1:balqyz", "source-telegram-id"))
            put("avatarTelegramPlaylistUrls", JSONObject().put("p1:balqyz", "https://t.me/source"))
        }

        store.importProfilePreferences(
            "recipient", backup, mapOf("source-last" to "source-last"), emptyMap(),
            restoreAvatarSelection = false
        )

        assertEquals("p1:balqyz", store.selectedAvatar("recipient"))
        assertEquals("recipient-last", store.lastVideoId("recipient"))
        assertEquals("TELEGRAM", store.selectedAvatarSource("recipient", "p1:balqyz"))
        assertEquals(null, store.selectedAvatarTelegramPlaylistId("recipient", "p1:balqyz"))
    }

    @Test
    fun sameProfileRestoreImportsDriveAvatarButIgnoresLegacyTelegramFields() {
        val backup = JSONObject().apply {
            put("selectedAvatar", "p2:via")
            put("avatarSources", JSONObject()
                .put("p2:via", "DRIVE")
                .put("p1:balqyz", "TELEGRAM"))
            put("avatarTelegramPlaylists", JSONObject().put("p1:balqyz", "legacy-telegram-id"))
        }

        store.importProfilePreferences("profile-a", backup, emptyMap(), emptyMap(), restoreAvatarSelection = true)

        assertEquals("p2:via", store.selectedAvatar("profile-a"))
        assertEquals("DRIVE", store.selectedAvatarSource("profile-a", "p2:via"))
        assertEquals(null, store.selectedAvatarSource("profile-a", "p1:balqyz"))
        assertEquals(null, store.selectedAvatarTelegramPlaylistId("profile-a", "p1:balqyz"))
    }

    @Test
    fun playbackQualityAndSpeedAreSavedAndRestoredPerProfileOnly() {
        store.setSpeed("profile-a", 2.5f)
        store.setQuality("profile-a", "720p")
        store.setSpeed("recipient", 1.25f)
        store.setQuality("recipient", "Original")

        val backup = store.exportProfilePreferences("profile-a", emptySet())
        store.importProfilePreferences("recipient", backup, emptyMap(), restoreAvatarSelection = false)
        assertEquals(1.25f, store.speed("recipient"), 0.001f)
        assertEquals("Original", store.quality("recipient"))

        store.importProfilePreferences("profile-a", backup, emptyMap(), restoreAvatarSelection = true)
        assertEquals(2.5f, store.speed("profile-a"), 0.001f)
        assertEquals("720p", store.quality("profile-a"))
    }

    @Test
    fun sameProfilePlaybackSessionRestoresWithMappedMediaIds() {
        store.savePlaybackSession(
            profileId = "profile-a",
            category = 1,
            avatarId = "p2:via",
            telegramPlaylistId = null,
            mediaId = "source-current",
            positionMs = 4567L,
            queueIds = listOf("source-current", "source-next")
        )
        val backup = store.exportProfilePreferences(
            "profile-a",
            setOf("source-current", "source-next")
        )
        store.importProfilePreferences(
            "profile-a",
            backup,
            mapOf("source-current" to "target-current", "source-next" to "target-next"),
            restoreAvatarSelection = true
        )

        val restored = store.playbackSession("profile-a")
        assertEquals("target-current", restored?.mediaId)
        assertEquals(listOf("target-current", "target-next"), restored?.queueIds)
        assertEquals(4567L, restored?.positionMs)
        assertEquals("p2:via", restored?.avatarId)
    }

    @Test
    fun playbackSessionIsNotExportedWhenItReferencesTelegramOrForeignMedia() {
        store.savePlaybackSession(
            profileId = "profile-a",
            category = 1,
            avatarId = "p2:via",
            telegramPlaylistId = "telegram-playlist",
            mediaId = "source-current",
            positionMs = 1000L,
            queueIds = listOf("source-current")
        )
        val backup = store.exportProfilePreferences("profile-a", setOf("source-current"))
        assertFalse(backup.has("playbackSession"))
    }

    @Test
    fun engagementRestoreMergesWithoutReducingCountersOrDuplicatingComments() {
        store.addLike("recipient-video")
        store.addLike("recipient-video")
        store.addLike("recipient-video")
        store.addView("recipient-video")
        store.addComment("recipient-video", "Komentar lokal", "profile-b", "Penerima", "👤")
        store.addComment("recipient-video", "Komentar bersama", "profile-a", "Pengguna", "🎬")

        val incomingComments = org.json.JSONArray().put(
            JSONObject()
                .put("text", "Komentar bersama")
                .put("authorProfileId", "profile-a")
                .put("authorName", "Pengguna")
                .put("authorAvatar", "🎬")
        ).put(
            JSONObject()
                .put("text", "Komentar backup baru")
                .put("authorProfileId", "profile-a")
                .put("authorName", "Pengguna")
                .put("authorAvatar", "🎬")
        )
        val engagement = org.json.JSONArray().put(
            JSONObject()
                .put("mediaId", "source-video")
                .put("likes", 1)
                .put("views", 5)
                .put("comments", incomingComments)
        )

        store.importMediaEngagement(engagement, mapOf("source-video" to "recipient-video"))

        assertEquals(3, store.likeCount("recipient-video"))
        assertEquals(5, store.viewCount("recipient-video"))
        assertEquals(
            listOf("Komentar lokal", "Komentar bersama", "Komentar backup baru"),
            store.comments("recipient-video").map { it.text }
        )
    }

    @Test
    fun engagementAndRecentlyWatchedHistoryFollowMappedMediaIds() {
        store.addLike("source-video")
        store.addLike("source-video")
        store.addView("source-video")
        store.addView("source-video")
        store.addComment("source-video", "Komentar backup", "profile-a", "Pengguna", "👤")
        store.markRecentlyWatched("profile-a", "untuk-mu", "source-video", 123456L)

        val engagement = store.exportMediaEngagement(setOf("source-video"))
        val preferences = store.exportProfilePreferences("profile-a", setOf("source-video"))
        val mapping = mapOf("source-video" to "recipient-video")

        store.importMediaEngagement(engagement, mapping)
        store.importProfilePreferences("recipient", preferences, mapping)

        assertEquals(2, store.likeCount("recipient-video"))
        assertEquals(2, store.viewCount("recipient-video"))
        assertEquals("Komentar backup", store.comments("recipient-video").single().text)
        assertEquals(listOf("recipient-video"), store.recentlyWatchedIds("recipient", "untuk-mu"))
    }
}
