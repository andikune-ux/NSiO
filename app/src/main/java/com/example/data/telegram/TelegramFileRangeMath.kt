package com.example.data.telegram

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Math for TDLib's local media files.
 *
 * TDLib writes downloaded ranges into a sparse file at their ABSOLUTE logical
 * offsets (pwrite). `downloadOffset` marks where the current downloaded window
 * starts and `downloadedPrefixSize` is the number of bytes available from that
 * offset. A read at byte N must therefore seek to byte N in the local file, not
 * to `N - downloadOffset`. Treating the local file as relative to downloadOffset
 * replays the first chunk for every later range and corrupts the media stream.
 */
internal object TelegramFileRangeMath {
    fun availablePrefix(
        downloadedPrefixSize: Long,
        pathLength: Long,
        downloadOffset: Long,
        downloadCompleted: Boolean
    ): Long = if (downloadCompleted) {
        // A completed file is readable from byte zero even when TDLib's metadata
        // still reports the last partial download offset/prefix.
        maxOf(downloadedPrefixSize.coerceAtLeast(0L), pathLength.coerceAtLeast(0L))
    } else {
        downloadedPrefixSize.coerceAtLeast(0L)
    }

    /** First byte that can be read from the local TDLib file. */
    fun rangeStart(downloadOffset: Long, downloadCompleted: Boolean): Long =
        if (downloadCompleted) 0L else downloadOffset.coerceAtLeast(0L)

    fun contains(
        offset: Long,
        downloadOffset: Long,
        availablePrefix: Long,
        pathLength: Long,
        downloadCompleted: Boolean = false
    ): Boolean {
        if (offset < 0L || availablePrefix <= 0L || pathLength <= 0L) return false
        val start = rangeStart(downloadOffset, downloadCompleted)
        if (offset < start) return false
        val logicalEnd = start + availablePrefix.coerceAtMost(Long.MAX_VALUE - start)
        return offset < logicalEnd && offset < pathLength
    }

    fun readableByteCount(limit: Long, logicalAvailable: Long, physicalAvailable: Long): Int {
        require(limit > 0L && logicalAvailable >= 0L && physicalAvailable >= 0L)
        return minOf(limit, logicalAvailable, physicalAvailable, Int.MAX_VALUE.toLong()).toInt()
    }

    @Throws(IOException::class)
    fun readAvailableRange(
        path: File,
        offset: Long,
        downloadOffset: Long,
        availablePrefix: Long,
        limit: Long,
        downloadCompleted: Boolean = false
    ): ByteArray {
        if (!path.isFile) throw IOException("File lokal TDLib tidak tersedia.")
        if (!contains(offset, downloadOffset, availablePrefix, path.length(), downloadCompleted)) {
            throw IOException("Rentang byte belum tersedia secara lokal.")
        }
        val start = rangeStart(downloadOffset, downloadCompleted)
        val logicalEnd = start + availablePrefix.coerceAtMost(Long.MAX_VALUE - start)
        val logicalAvailable = (logicalEnd - offset).coerceAtLeast(0L)
        val physicalAvailable = (path.length() - offset).coerceAtLeast(0L)
        val count = readableByteCount(limit, logicalAvailable, physicalAvailable)
        if (count <= 0) throw IOException("Tidak ada byte yang dapat dibaca pada rentang ini.")
        return RandomAccessFile(path, "r").use { input ->
            input.seek(offset)
            ByteArray(count).also(input::readFully)
        }
    }
}
