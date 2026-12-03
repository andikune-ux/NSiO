package com.example.data.backup

import org.junit.Assert.assertEquals\nimport org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupProfileIsolationTest {
    @Test
    fun profileScopedSettingsRestoreOnlyForMatchingStableIdentity() {
        assertTrue(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", "profile-a"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", "profile-b"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("", "profile-b"))
        assertFalse(BackupUtils.shouldRestoreProfileScopedSettings("profile-a", ""))
    }

    @Test
    fun tikTodPreferencesDropTelegramMediaAndPlaylistReferences() {
        val preferences = org.json.JSONObject().apply {
            put("lastVideoId", "telegram-media")
            put("knownVideos", org.json.JSONArray().put("drive-media").put("telegram-media"))
            put("newVideos", org.json.JSONArray().put("telegram-media"))
            put("jedagJedugPlaylistIds", org.json.JSONArray().put("drive-playlist").put("telegram-playlist"))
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
