package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramTdlibDataSourceTest {
    private val uri = Uri.parse("telegram://media/123/456/789.mp4")

    private fun readAt(
        bytes: ByteArray,
        position: Long,
        length: Long,
        rangeReader: (Long, Long) -> ByteArray = { offset, limit ->
            val start = offset.toInt()
            val end = minOf(bytes.size.toLong(), offset + limit).toInt()
            if (start >= end) ByteArray(0) else bytes.copyOfRange(start, end)
        }
    ): ByteArray {
        var released = 0
        val source = TelegramTdlibDataSource(
            fileSizeProvider = { bytes.size.toLong() },
            rangeReader = { _, offset, limit -> rangeReader(offset, limit) },
            beginStreamLease = { true },
            endStreamLease = { released++ }
        )
        try {
            source.open(
                DataSpec.Builder()
                    .setUri(uri)
                    .setPosition(position)
                    .setLength(length)
                    .build()
            )
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(37)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        } finally {
            source.close()
            assertEquals(1, released)
        }
    }

    @Test
    fun rejectsMalformedTelegramIdentityBeforeRequestingFileMetadata() {
        var metadataRequested = false
        val source = TelegramTdlibDataSource(
            fileSizeProvider = { metadataRequested = true; 1024L },
            rangeReader = { _, _, _ -> byteArrayOf(1) },
            beginStreamLease = { true },
            endStreamLease = {}
        )
        try {
            source.open(DataSpec.Builder().setUri(Uri.parse("telegram://media/not-a-chat/456/789.mp4")).build())
            throw AssertionError("Malformed Telegram identity should be rejected")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("Identitas chat"))
        } finally {
            source.close()
        }
        assertEquals(false, metadataRequested)
    }

    @Test
    fun cacheIdentityRequiresValidChatMessageAndFileCoordinates() {
        assertEquals("telegram:-100123:456:789", TelegramTdlibDataSource.cacheIdentity(
            "telegram://media/-100123/456/789.mp4"
        ))
        assertEquals(null, TelegramTdlibDataSource.cacheIdentity(
            "telegram://media/not-a-chat/456/789.mp4"
        ))
        assertEquals(null, TelegramTdlibDataSource.cacheIdentity(
            "telegram://media/-100123/0/789.mp4"
        ))
    }

    @Test
    fun dataSourceReadsInitialRangeThenSupportsForwardAndBackwardSeek() {
        val bytes = ByteArray(1024) { (it * 7).toByte() }
        assertArrayEquals(bytes.copyOfRange(0, 180), readAt(bytes, 0L, 180L))
        assertArrayEquals(bytes.copyOfRange(700, 900), readAt(bytes, 700L, 200L))
        assertArrayEquals(bytes.copyOfRange(90, 170), readAt(bytes, 90L, 80L))
    }

    @Test
    fun dataSourceContinuesAcrossGrowingPartialTdlibRanges() {
        val bytes = ByteArray(256) { (it + 3).toByte() }
        var availableEnd = 32L
        var requests = 0
        val actual = readAt(bytes, 0L, 96L) { offset, limit ->
            requests++
            if (requests == 2) availableEnd = 96L
            val end = minOf(availableEnd, offset + limit).toInt()
            val start = offset.toInt()
            if (start >= end) ByteArray(0) else bytes.copyOfRange(start, end)
        }
        assertArrayEquals(bytes.copyOfRange(0, 96), actual)
        assertEquals(true, requests >= 2)
    }
    @Test
    fun closeInterruptsOnlyTheBlockedDataSourceRead() {
        val enteredRangeRead = CountDownLatch(1)
        val interruptedRangeRead = CountDownLatch(1)
        val allowRangeReadToExit = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val releaseCount = java.util.concurrent.atomic.AtomicInteger(0)
        val source = TelegramTdlibDataSource(
            fileSizeProvider = { 1024L },
            rangeReader = { _, _, _ ->
                enteredRangeRead.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (interrupted: InterruptedException) {
                    interruptedRangeRead.countDown()
                    // Simulate a blocking native/TDLib bridge that takes time to unwind
                    // after interruption. Cache cleanup must still see the lease.
                    allowRangeReadToExit.await()
                    throw interrupted
                }
                byteArrayOf(1)
            },
            beginStreamLease = { true },
            endStreamLease = { releaseCount.incrementAndGet() }
        )
        source.open(DataSpec.Builder().setUri(uri).setLength(64L).build())
        val reader = Thread {
            try {
                source.read(ByteArray(16), 0, 16)
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        reader.start()
        assertTrue("Range reader did not start", enteredRangeRead.await(2, TimeUnit.SECONDS))
        source.close()
        assertTrue("Range reader was not interrupted", interruptedRangeRead.await(2, TimeUnit.SECONDS))
        assertEquals("Lease must remain active until the read exits", 0, releaseCount.get())
        allowRangeReadToExit.countDown()
        reader.join(2_000L)
        assertTrue("Closing the DataSource must release its blocked read", !reader.isAlive)
        assertTrue("Blocked read should fail as an IOException", failure.get() is IOException)
        assertEquals("Lease must be released exactly once", 1, releaseCount.get())
    }

}
