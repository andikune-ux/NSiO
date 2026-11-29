package com.example.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramHistoryPaginationTest {
    @Test
    fun continuesAfterShortNonEmptyHistoryPage() {
        assertEquals(
            TelegramHistoryPageAction.CONTINUE,
            telegramHistoryPageAction(returnedMessageCount = 23, usableMessageCount = 23)
        )
    }

    @Test
    fun completesOnlyWhenTelegramReturnsAnEmptyPage() {
        assertEquals(
            TelegramHistoryPageAction.COMPLETE,
            telegramHistoryPageAction(returnedMessageCount = 0, usableMessageCount = 0)
        )
    }

    @Test
    fun failsWhenTelegramRepeatsPageWithoutOlderMessages() {
        assertEquals(
            TelegramHistoryPageAction.STALLED,
            telegramHistoryPageAction(returnedMessageCount = 100, usableMessageCount = 0)
        )
    }

    @Test
    fun continuesWhenSomeMessagesAreOlderThanCursor() {
        assertEquals(
            TelegramHistoryPageAction.CONTINUE,
            telegramHistoryPageAction(returnedMessageCount = 100, usableMessageCount = 72)
        )
    }
    @Test
    fun checkpointsAreIsolatedBetweenPlaylistsUsingTheSameTelegramChat() {
        val first = telegramHistoryCheckpointKeys("playlist-one")
        val second = telegramHistoryCheckpointKeys("playlist-two")

        assertEquals("last_seen_message_v3_playlist-one", first.checkpoint)
        assertEquals("history_backfill_complete_v3_playlist-one", first.backfillComplete)
        assertEquals(false, first == second)
    }

}
