package com.example.data.telegram

import org.junit.Assert.assertEquals
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TelegramMediaCatalogStoreTest {
    @Test
    fun keepsExistingMeaningfulTitleWhenRefreshHasOnlyGenericMetadata() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        File(context.filesDir, "telegram").deleteRecursively()
        val store = TelegramMediaCatalogStore(context)
        try {
            val original = TelegramClientManager.TelegramMedia(
                chatId = -100321L,
                messageId = 77L,
                title = "Judul asli dari Telegram",
                fileId = 701,
                isPhoto = false,
                mimeType = "video/mp4",
                caption = "Judul asli dari Telegram\\nDeskripsi",
                createdAt = 1000L,
                thumbnailFileId = 702
            )
            store.upsert(-100321L, listOf(original), "Channel")
            val refreshed = original.copy(
                title = "Video Telegram",
                fileId = 703,
                caption = "",
                thumbnailFileId = 704
            )
            store.upsert(-100321L, listOf(refreshed), "Channel")
            val saved = store.list(-100321L).single()
            assertEquals("Judul asli dari Telegram", saved.title)
            assertEquals(703, saved.fileId)
            assertEquals(704, saved.thumbnailFileId)
        } finally {
            store.close()
        }
    }
    @Test
    fun persistsMoreThanFiveHundredMediaEntriesWithoutTruncation() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        File(context.filesDir, "telegram").deleteRecursively()
        val entries = (1L..750L).map { messageId ->
            TelegramClientManager.TelegramMedia(
                chatId = -100123L,
                messageId = messageId,
                title = "Video $messageId",
                fileId = messageId.toInt(),
                isPhoto = false,
                mimeType = "video/mp4",
                createdAt = messageId,
                thumbnailFileId = 0
            )
        }

        val store = TelegramMediaCatalogStore(context)
        try {
            store.upsert(-100123L, entries, "Pemandangan")
            assertEquals(750, store.list(-100123L).size)
            assertEquals(750, store.fileIds(-100123L).size)
            assertTrue(store.remove(-100123L, setOf(1L, 2L, 3L)))
            assertEquals(747, store.list(-100123L).size)
            assertEquals(0, store.list(-100456L).size)
        } finally {
            store.close()
        }
    }
}
