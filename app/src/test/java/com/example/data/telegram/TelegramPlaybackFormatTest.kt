package com.example.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramPlaybackFormatTest {
    @Test
    fun mapsKnownVideoContainersWithoutRelabelingThemAsMp4() {
        assertEquals(TelegramPlaybackFormat("mp4", "video/mp4"), resolveTelegramPlaybackFormat("video/mp4"))
        assertEquals(TelegramPlaybackFormat("webm", "video/webm"), resolveTelegramPlaybackFormat("video/webm"))
        assertEquals(TelegramPlaybackFormat("mkv", "video/x-matroska"), resolveTelegramPlaybackFormat("video/x-matroska"))
    }

    @Test
    fun recognizesVideoDocumentsWithGenericMimeFromFilename() {
        assertEquals("video/mp4", telegramDocumentMimeType("application/octet-stream", "clip.mp4"))
        assertEquals("video/x-matroska", telegramDocumentMimeType("application/octet-stream", "movie.mkv"))
        assertEquals("video/webm", telegramDocumentMimeType("", "clip.webm"))
        assertEquals("video/x-msvideo", telegramDocumentMimeType("binary/octet-stream", "recording.avi"))
    }

    @Test
    fun recognizesImageDocumentsWithGenericMimeFromFilename() {
        assertEquals("image/jpeg", telegramDocumentMimeType("application/octet-stream", "photo.jpg"))
        assertEquals("image/png", telegramDocumentMimeType("", "image.png"))
    }

    @Test
    fun doesNotOverrideExplicitNonMediaMimeOrUnknownExtensions() {
        assertNull(telegramDocumentMimeType("application/pdf", "renamed.mp4"))
        assertNull(telegramDocumentMimeType("application/octet-stream", "archive.zip"))
    }
    @Test
    fun leavesUnknownContainersForExtractorSniffing() {
        assertEquals(TelegramPlaybackFormat("bin", null), resolveTelegramPlaybackFormat("application/octet-stream"))
        assertNull(telegramPlaybackMimeType("application/octet-stream", "telegram://media/1/2/3.bin"))
    }

    @Test
    fun resolvesMimeTypeFromStreamExtensionWhenMetadataIsMissing() {
        assertEquals("video/webm", telegramPlaybackMimeType(null, "telegram://media/1/2/3.webm"))
        assertEquals("video/x-matroska", telegramPlaybackMimeType(null, "telegram://media/1/2/3.mkv"))
    }
    @Test
    fun mapsTelegramPhotoFormatsWithoutTreatingThemAsMp4() {
        assertEquals(TelegramPlaybackFormat("jpg", "image/jpeg"), resolveTelegramPlaybackFormat("image/jpeg"))
        assertEquals(TelegramPlaybackFormat("png", "image/png"), resolveTelegramPlaybackFormat("image/png"))
        assertEquals(TelegramPlaybackFormat("webp", "image/webp"), resolveTelegramPlaybackFormat("image/webp"))
        assertEquals("image/jpeg", telegramPlaybackMimeType("image/jpeg", "telegram://media/1/2/3.jpg"))
    }


    @Test
    fun legacyTelegramHttpsRowsAreRewrittenToTdlibMediaUris() {
        assertEquals(
            "telegram://media/-100123/456/789.mp4",
            telegramPlaybackUrl(
                "https://cdn.telegram.example/video/old-token.mp4",
                "chatId=-100123&messageId=456&fileId=789&mimeType=video/mp4"
            )
        )
    }

    @Test
    fun telegramPlaybackUriUsesMimeWhenLegacyUrlHasNoExtension() {
        assertEquals(
            "telegram://media/123/456/789.webm",
            telegramPlaybackUrl(
                "https://expired.example/stream",
                "chatId=123&messageId=456&fileId=789&mimeType=video/webm"
            )
        )
    }

    @Test
    fun incompleteTelegramMetadataNeverFallsBackToHttpUrl() {
        assertNull(telegramPlaybackUrl("https://expired.example/video.mp4", "chatId=123&messageId=456"))
    }
}
