package com.example.data.telegram

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * TDLib's local path can contain only the currently downloaded file part.
 * Physical byte zero in that path corresponds to downloadOffset.
 */
internal object TelegramFileRangeMath {
    fun availablePrefix(
        downloadedPrefixSize: Long,
        pathLength: Long,
        downloadOffset: Long,
        downloadCompleted: Boolean
    ): Long = if (downloadCompleted) {
        maxOf(downloadedPrefixSize.coerceAtLeast(0L), pathLength.coerceAtLeast(0L))
    } else {
        downloadedPrefixSize.coerceAtLeast(0L)
    }

    fun relativeOffset(offset: Long, downloadOffset: Long): Long? {
        if (offset < downloadOffset) return null
        return offset - downloadOffset
    }

    fun contains(offset: Long, downloadOffset: Long, availablePrefix: Long, pathLength: Long): Boolean {
        val relative = relativeOffset(offset, downloadOffset) ?: return false
        return availablePrefix > 0L && relative < availablePrefix && relative < pathLength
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
        limit: Long
    ): ByteArray {
        if (!path.isFile) throw IOException("File lokal TDLib tidak tersedia.")
        val relative = relativeOffset(offset, downloadOffset)
            ?: throw IOException("Offset berada sebelum rentang lokal TDLib.")
        if (!contains(offset, downloadOffset, availablePrefix, path.length())) {
            throw IOException("Rentang byte belum tersedia secara lokal.")
        }
        val count = readableByteCount(
            limit,
            availablePrefix - relative,
            (path.length() - relative).coerceAtLeast(0L)
        )
        if (count <= 0) throw IOException("Tidak ada byte yang dapat dibaca pada rentang ini.")
        return RandomAccessFile(path, "r").use { input ->
            input.seek(relative)
            ByteArray(count).also(input::readFully)
        }
    }
}
