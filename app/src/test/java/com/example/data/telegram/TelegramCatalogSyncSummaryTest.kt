package com.example.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramCatalogSyncSummaryTest {
    @Test
    fun reportsThatNewMediaWasAutomaticallyAddedAndShowsPersistedTotal() {
        assertEquals(
            "Channel diperbarui: 3 media baru otomatis ditambahkan. Total media tersimpan di playlist: 8.",
            TelegramCatalogSync.formatRefreshSummary("Channel", 3, 8)
        )
    }

    @Test
    fun reportsNoNewMediaWithoutClaimingThatPlaylistIsEmpty() {
        assertEquals(
            "Channel sudah diperiksa. Tidak ada media baru sejak checkpoint terakhir. Total media tersimpan di playlist: 12.",
            TelegramCatalogSync.formatRefreshSummary("Channel", 0, 12)
        )
    }

    @Test
    fun clampsInvalidCountsToZero() {
        assertEquals(
            "Sumber Telegram sudah diperiksa. Tidak ada media baru sejak checkpoint terakhir. Total media tersimpan di playlist: 0.",
            TelegramCatalogSync.formatRefreshSummary("Sumber Telegram", -2, -5)
        )
    }
}
