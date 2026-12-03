package com.example.tiktok

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TikTodLocalStoreTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun legacyStringCommentsRemainReadableAndNewCommentsKeepTheirAuthors() {
        val prefs = context.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString("comments:media-a", JSONArray().put("Komentar lama").toString()).commit()

        val store = TikTodLocalStore(context)
        val legacy = store.comments("media-a").single()
        assertEquals("Komentar lama", legacy.text)
        assertEquals("Pengguna lama", legacy.authorName)

        val next = store.addComment("media-a", "Komentar baru", "profile-a", "Andi", "🙂")
        assertEquals(2, next.size)
        assertEquals("Andi", next.last().authorName)
        assertEquals("profile-a", next.last().authorProfileId)
        assertEquals("🙂", next.last().authorAvatar)
        assertEquals("Andi", store.comments("media-a").last().authorName)
    }

    @Test
    fun profileBackupOmitsTelegramAvatarBindingsAndIgnoresLegacyTelegramFields() {
        val prefs = context.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = TikTodLocalStore(context)
        store.setSelectedAvatarSource("profile-a", "p2:balqyz", "TELEGRAM")
        store.setSelectedAvatarTelegramPlaylistId("profile-a", "p2:balqyz", "old-playlist")
        store.setSelectedAvatarTelegramPlaylistUrl("profile-a", "p2:balqyz", "telegram://chat/-1001234567890")
        store.setJedagJedugPlaylistIds("profile-a", setOf("old-jedag"))

        val payload = store.exportProfilePreferences("profile-a")
        assertTrue(!payload.has("avatarTelegramPlaylists"))
        assertTrue(!payload.has("avatarTelegramPlaylistUrls"))
        assertTrue(!payload.toString().contains("old-playlist"))
        assertTrue(!payload.toString().contains("telegram://"))

        prefs.edit().clear().commit()
        store.importProfilePreferences(
            "profile-a",
            payload,
            emptyMap(),
            mapOf("old-jedag" to "new-jedag")
        )

        assertEquals(null, store.selectedAvatarSource("profile-a", "p2:balqyz"))
        assertEquals(null, store.selectedAvatarTelegramPlaylistId("profile-a", "p2:balqyz"))
        assertEquals(null, store.selectedAvatarTelegramPlaylistUrl("profile-a", "p2:balqyz"))
        assertEquals(setOf("new-jedag"), store.jedagJedugPlaylistIds("profile-a"))
    }

    @Test
    fun explicitRestoreCanCorrectAConfirmedAvatarOwner() {
        val prefs = context.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = TikTodLocalStore(context)
        store.assignVideos("profile-a", listOf("jj-video"), "p1:rawina")
        store.assignVideos("profile-a", listOf("jj-video"), "p2:balqyz")
        assertEquals("p1:rawina", store.avatarAssignments("profile-a")["jj-video"])
        store.assignVideos("profile-a", listOf("jj-video"), "p2:balqyz", forceReassignment = true)
        assertEquals("p2:balqyz", store.avatarAssignments("profile-a")["jj-video"])
    }

    @Test
    fun malformedAvatarAssignmentsArePreservedBeforeNewWrites() {
        val prefs = context.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString("avatar_assignments:profile-a", "{broken-json").commit()

        val store = TikTodLocalStore(context)
        assertTrue(store.avatarAssignments("profile-a").isEmpty())
        assertEquals("{broken-json", store.corruptAvatarAssignmentsBackup("profile-a"))

        store.assignVideos("profile-a", listOf("new-video"), "p2:balqyz")
        assertEquals("{broken-json", store.corruptAvatarAssignmentsBackup("profile-a"))
        assertEquals("p2:balqyz", store.avatarAssignments("profile-a")["new-video"])
    }
}
