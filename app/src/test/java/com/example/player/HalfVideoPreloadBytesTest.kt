package com.example.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HalfVideoPreloadBytesTest {
    @Test
    fun preloadsHalfOfKnownVideoSize() {
        assertEquals(10L * 1024L * 1024L, halfVideoPreloadBytes(20L * 1024L * 1024L))
    }

    @Test
    fun keepsAtLeastOneByteForTinyKnownFiles() {
        assertEquals(1L, halfVideoPreloadBytes(1L))
    }

    @Test
    fun skipsUnknownOrInvalidFileSizes() {
        assertNull(halfVideoPreloadBytes(-1L))
        assertNull(halfVideoPreloadBytes(0L))
        assertNull(halfVideoPreloadBytes(-2L))
    }
}
