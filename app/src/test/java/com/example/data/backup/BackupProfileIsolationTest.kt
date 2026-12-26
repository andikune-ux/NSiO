package com.example.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupProfileIsolationTest {
    @Test
    fun profileBackupEncryptionSupportsFourAndSixDigitProfilePins() {
        listOf("1234", "123456").forEach { pin ->
            val encrypted = ProfileBackupCrypto.encrypt(
                """{"backupType":"PROFILE_BACKUP","profile":{"id":"profile-a"}}""",
                pin
            )
            val envelope = org.json.JSONObject(encrypted)
            assertTrue(ProfileBackupCrypto.isEncrypted(envelope))
            val decrypted = ProfileBackupCrypto.decrypt(envelope, pin)
            assertTrue(decrypted.contains("profile-a"))
        }
    }

    @Test
    fun restoredProfileAvatarEncodedSizeIsBoundedBeforeDecode() {
        val maxEncodedLength = ((BackupUtils.MAX_PROFILE_AVATAR_BYTES + 2) / 3) * 4
        assertTrue(BackupUtils.isProfileAvatarBase64WithinLimit(""))
        assertTrue(BackupUtils.isProfileAvatarBase64WithinLimit("A".repeat(maxEncodedLength)))
        assertFalse(BackupUtils.isProfileAvatarBase64WithinLimit("A".repeat(maxEncodedLength + 1)))
    }

    @Test
    fun profileScopedSettingsRestoreOnlyForMatchingStableIdentity() {
        assertTrue(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", "profile-a"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", "profile-b"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("", "profile-b"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", ""))
    }

    @Test
    fun cloudStreamProfileDataRestoresOnlyForMatchingStableIdentity() {
        assertTrue(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", "profile-a"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", "profile-b"))
    }

    @Test
    fun tikTodPreferencesDropTelegramMediaAndPlaylistReferences() {
        val preferences = org.json.JSONObject().apply {
            put("lastVideoId", "telegram-media")
            put("knownVideos", org.json.JSONArray().put("drive-media").put("telegram-media"))
            put("newVideos", org.json.JSONArray().put("telegram-media"))
            put("jedagJedugPlaylistIds", org.json.JSONArray().put("drive-playlist").put("telegram-playlist"))
            put("recentlyWatched", org.json.JSONArray().put(
                org.json.JSONObject().put("collectionKey", "untuk-mu").put(
                    "videos", org.json.JSONArray()
                        .put(org.json.JSONObject().put("mediaId", "drive-media").put("watchedAt", 100L))
                        .put(org.json.JSONObject().put("mediaId", "telegram-media").put("watchedAt", 200L))
                )
            ).put(
                org.json.JSONObject().put("collectionKey", "telegram-feed").put(
                    "videos", org.json.JSONArray().put(org.json.JSONObject().put("mediaId", "telegram-media").put("watchedAt", 300L))
                )
            ))
        }

        val sanitized = BackupUtils.sanitizeTikTodPreferencesForBackup(
            preferences,
            setOf("telegram-media"),
            setOf("telegram-playlist")
        )

        assertEquals("", sanitized.getString("lastVideoId"))
        assertEquals(listOf("drive-media"), (0 until sanitized.getJSONArray("knownVideos").length()).map { sanitized.getJSONArray("knownVideos").getString(it) })
        assertEquals(0, sanitized.getJSONArray("newVideos").length())
        assertEquals(listOf("drive-playlist"), (0 until sanitized.getJSONArray("jedagJedugPlaylistIds").length()).map { sanitized.getJSONArray("jedagJedugPlaylistIds").getString(it) })
        val histories = sanitized.getJSONArray("recentlyWatched")
        assertEquals(1, histories.length())
        assertEquals("untuk-mu", histories.getJSONObject(0).getString("collectionKey"))
        assertEquals("drive-media", histories.getJSONObject(0).getJSONArray("videos").getJSONObject(0).getString("mediaId"))
    }

    @Test
    fun telegramReferencesAreRecognizedAcrossSourceAndUrlMetadata() {
        assertTrue(BackupUtils.isTelegramSourceReference("TELEGRAM", "https://example.com/video"))
        assertTrue(BackupUtils.isTelegramSourceReference("LINK", "tg://resolve?domain=sample"))
        assertTrue(BackupUtils.isTelegramSourceReference("LINK", "https://t.me/sample"))
        assertTrue(BackupUtils.isTelegramSourceReference(
            "LINK", "https://example.com/file", extraInfo = "chat_id=123&message_id=456"
        ))
        assertFalse(BackupUtils.isTelegramSourceReference("DRIVE", "https://drive.google.com/file/d/123"))
    }
}
