package com.example.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramPlaybackVerificationCacheTest {
    @Test
    fun reusesOnlyExactMessageWithinSameClientGeneration() {
        val cache = TelegramPlaybackVerificationCache()
        cache.remember(10L, 20L, 30, 4L, 1_000L)
        assertEquals(30, cache.resolve(10L, 20L, 4L, 1_500L))
        assertNull(cache.resolve(10L, 21L, 4L, 1_500L))
        assertNull(cache.resolve(10L, 20L, 5L, 1_500L))
    }

    @Test
    fun expiresAndInvalidatesVerification() {
        val cache = TelegramPlaybackVerificationCache(ttlMillis = 1_000L)
        cache.remember(10L, 20L, 30, 4L, 1_000L)
        assertNull(cache.resolve(10L, 20L, 4L, 2_001L))
        cache.remember(10L, 20L, 31, 4L, 3_000L)
        cache.invalidate(10L, 20L)
        assertNull(cache.resolve(10L, 20L, 4L, 3_100L))
    }
}
