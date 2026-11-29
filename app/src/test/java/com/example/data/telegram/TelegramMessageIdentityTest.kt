package com.example.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramMessageIdentityTest {
    @Test
    fun recoversIdentityFromStableMediaIdWhenExtraInfoWasLost() {
        val identity = resolveTelegramMessageIdentity(
            itemId = "telegram:default:-100123456:987654",
            extraInfo = "",
            mediaUrl = "",
            sourceUrl = "telegram://chat/-100123456"
        )
        assertEquals(TelegramMessageIdentity(-100123456L, 987654L), identity)
    }

    @Test
    fun prefersExplicitMetadataAndCanRecoverFromCanonicalMediaUrl() {
        val identity = resolveTelegramMessageIdentity(
            itemId = "telegram:default:1:2",
            extraInfo = "chatId=-100777&messageId=888",
            mediaUrl = "telegram://media/-100999/999/123.mp4",
            sourceUrl = "telegram://chat/-100777"
        )
        assertEquals(TelegramMessageIdentity(-100777L, 888L), identity)
    }

    @Test
    fun recoversIdentityFromTelegramMediaUriWhenLegacyItemIdAndMetadataAreMissing() {
        val identity = resolveTelegramMessageIdentity(
            itemId = "legacy-restored-item",
            extraInfo = "",
            mediaUrl = "telegram://media/-100123456/987654/321.mp4",
            sourceUrl = "telegram://chat/-100123456"
        )
        assertEquals(TelegramMessageIdentity(-100123456L, 987654L), identity)
    }

    @Test
    fun returnsNullWhenNoStableMessageCoordinatesRemain() {
        assertNull(resolveTelegramMessageIdentity("legacy-item", "", "https://example.com/video.mp4", ""))
    }
}
