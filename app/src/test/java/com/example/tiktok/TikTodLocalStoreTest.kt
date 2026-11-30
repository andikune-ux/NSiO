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
    fun malformedAvatarAssignmentsArePreservedBeforeNewWrites() {
        val prefs = context.getSharedPreferences("nsio_tiktod_local", Context.MODE_PRIVATE)
        prefs.edit().putString("avatar_assignments:profile-a", "{broken-json").commit()

        val store = TikTodLocalStore(context)
        assertTrue(store.avatarAssignments("profile-a").isEmpty())
        assertEquals("{broken-json", store.corruptAvatarAssignmentsBackup("profile-a"))

        store.assignVideos("profile-a", listOf("new-video"), "p2:balqyz")
        assertEquals("{broken-json", store.corruptAvatarAssignmentsBackup("profile-a"))
        assertEquals("p2:balqyz", store.avatarAssignments("profile-a")["new-video"])
    }
}
