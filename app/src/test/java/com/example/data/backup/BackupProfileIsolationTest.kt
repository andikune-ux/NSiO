package com.example.data.backup

import org.junit.Assert.assertFalse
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
