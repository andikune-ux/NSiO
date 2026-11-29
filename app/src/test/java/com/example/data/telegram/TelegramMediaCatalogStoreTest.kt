package com.example.data.telegram

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TelegramMediaCatalogStoreTest {
    @Test
    fun persistsMoreThanFiveHundredMediaEntriesWithoutTruncation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("telegram_media_catalog.db")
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

        TelegramMediaCatalogStore(context).use { store ->
            store.upsert(-100123L, entries)
            assertEquals(750, store.list(-100123L).size)
            assertEquals(750, store.fileIds(-100123L).size)
            assertTrue(store.remove(-100123L, setOf(1L, 2L, 3L)))
            assertEquals(747, store.list(-100123L).size)
            assertEquals(750, store.list(-100456L).size.coerceAtLeast(0))
        }
    }
}
