package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

@UnstableApi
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
}
