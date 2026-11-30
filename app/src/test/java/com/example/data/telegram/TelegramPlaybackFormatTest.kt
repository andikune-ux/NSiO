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
    @Test
    fun rangeMathSupportsInitialMiddleEndAndBackwardSeekReads() {
        val prefix = TelegramFileRangeMath.availablePrefix(
            downloadedPrefixSize = 2_097_152L,
            pathLength = 2_097_152L,
            downloadOffset = 0L,
            downloadCompleted = false
        )
        // Initial read, a forward seek, an end-adjacent read, then a backward seek.
        listOf(0L, 512_000L, 2_000_000L, 128_000L).forEach { offset ->
            assertEquals(true, TelegramFileRangeMath.contains(offset, 0L, prefix, 2_097_152L))
        }
        assertEquals(false, TelegramFileRangeMath.contains(2_097_152L, 0L, prefix, 2_097_152L))
    }

    @Test
    fun rangeMathHonorsNonZeroPartialDownloadWindow() {
        val offsetStart = 4_194_304L
        val prefix = TelegramFileRangeMath.availablePrefix(
            downloadedPrefixSize = 700_000L,
            pathLength = offsetStart + 700_000L,
            downloadOffset = offsetStart,
            downloadCompleted = false
        )
        assertEquals(true, TelegramFileRangeMath.contains(offsetStart, offsetStart, prefix, offsetStart + 700_000L))
        assertEquals(true, TelegramFileRangeMath.contains(offsetStart + 699_999L, offsetStart, prefix, offsetStart + 700_000L))
        assertEquals(false, TelegramFileRangeMath.contains(offsetStart - 1L, offsetStart, prefix, offsetStart + 700_000L))
        assertEquals(false, TelegramFileRangeMath.contains(offsetStart + 700_000L, offsetStart, prefix, offsetStart + 700_000L))
        assertEquals(256_000, TelegramFileRangeMath.readableByteCount(512_000L, 256_000L, 300_000L))
    }

    @Test
    fun completedFileCanUseActualPhysicalLengthWhenPrefixMetadataLags() {
        val prefix = TelegramFileRangeMath.availablePrefix(
            downloadedPrefixSize = 0L,
            pathLength = 1_500_000L,
            downloadOffset = 0L,
            downloadCompleted = true
        )
        assertEquals(1_500_000L, prefix)
        assertEquals(
            true,
            TelegramFileRangeMath.contains(
                offset = 1_499_999L,
                downloadOffset = 0L,
                availablePrefix = prefix,
                pathLength = 1_500_000L,
                downloadCompleted = true
            )
        )
        assertEquals(0, TelegramFileRangeMath.readableByteCount(512_000L, 0L, 0L))
    }

    @Test
    fun partialTdlibFileReadsUseAbsoluteOffsetsAndSupportRepeatedSeeks() {
        val localPart = java.io.File.createTempFile("nsio-telegram-range", ".bin")
        try {
            val bytes = ByteArray(96) { (it + 20).toByte() }
            localPart.writeBytes(bytes)
            val available = TelegramFileRangeMath.availablePrefix(
                downloadedPrefixSize = bytes.size.toLong(),
                pathLength = localPart.length(),
                downloadOffset = 0L,
                downloadCompleted = false
            )

            val forward = TelegramFileRangeMath.readAvailableRange(localPart, 40L, 0L, available, 12L)
            assertEquals(bytes.sliceArray(40 until 52).toList(), forward.toList())

            val backward = TelegramFileRangeMath.readAvailableRange(localPart, 5L, 0L, available, 9L)
            assertEquals(bytes.sliceArray(5 until 14).toList(), backward.toList())

            val nearEnd = TelegramFileRangeMath.readAvailableRange(localPart, 90L, 0L, available, 20L)
            assertEquals(bytes.sliceArray(90 until 96).toList(), nearEnd.toList())
        } finally {
            localPart.delete()
        }
    }

    @Test
    fun partialTdlibSparseFileReadsAtAbsoluteLogicalOffsets() {
        val localPart = java.io.File.createTempFile("nsio-telegram-sparse", ".bin")
        try {
            val bytes = ByteArray(96) { (it + 40).toByte() }
            val downloadOffset = 4_194_304L
            java.io.RandomAccessFile(localPart, "rw").use { output ->
                output.seek(downloadOffset)
                output.write(bytes)
            }
            val available = TelegramFileRangeMath.availablePrefix(
                downloadedPrefixSize = bytes.size.toLong(),
                pathLength = localPart.length(),
                downloadOffset = downloadOffset,
                downloadCompleted = false
            )
            assertEquals(downloadOffset + bytes.size, localPart.length())

            val middle = TelegramFileRangeMath.readAvailableRange(
                localPart, downloadOffset + 40L, downloadOffset, available, 12L
            )
            assertEquals(bytes.sliceArray(40 until 52).toList(), middle.toList())

            val beginning = TelegramFileRangeMath.readAvailableRange(
                localPart, downloadOffset, downloadOffset, available, 4L
            )
            assertEquals(bytes.sliceArray(0 until 4).toList(), beginning.toList())
        } finally {
            localPart.delete()
        }
    }

    @Test
    fun completedTdlibFileReadsFromZeroEvenWithLateOffsetMetadata() {
        val localPart = java.io.File.createTempFile("nsio-telegram-complete", ".bin")
        try {
            val bytes = ByteArray(64) { it.toByte() }
            localPart.writeBytes(bytes)
            val available = TelegramFileRangeMath.availablePrefix(
                downloadedPrefixSize = 0L,
                pathLength = localPart.length(),
                downloadOffset = 4_194_304L,
                downloadCompleted = true
            )
            val read = TelegramFileRangeMath.readAvailableRange(
                path = localPart,
                offset = 8L,
                downloadOffset = 4_194_304L,
                availablePrefix = available,
                limit = 8L,
                downloadCompleted = true
            )
            assertEquals(bytes.sliceArray(8 until 16).toList(), read.toList())
        } finally {
            localPart.delete()
        }
    }

    @Test
    fun partialTdlibFileRejectsBytesOutsideTheDownloadedWindow() {
        val localPart = java.io.File.createTempFile("nsio-telegram-window", ".bin")
        try {
            val bytes = ByteArray(32) { it.toByte() }
            val start = 8_000L
            java.io.RandomAccessFile(localPart, "rw").use { output ->
                output.seek(start)
                output.write(bytes)
            }
            val prefix = TelegramFileRangeMath.availablePrefix(32L, localPart.length(), start, false)
            assertEquals(false, TelegramFileRangeMath.contains(start - 1L, start, prefix, localPart.length()))
            assertEquals(false, TelegramFileRangeMath.contains(start + 32L, start, prefix, localPart.length()))
            org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                TelegramFileRangeMath.readAvailableRange(localPart, start + 32L, start, prefix, 1L)
            }
        } finally {
            localPart.delete()
        }
    }

}
