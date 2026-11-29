package com.example.data.telegram

/**
 * Pure byte-window calculations shared by TDLib range reads and unit tests.
 * TDLib's local file can represent a partial window beginning at downloadOffset,
 * not necessarily a file whose logical byte zero is stored at physical byte zero.
 */
internal object TelegramFileRangeMath {
    fun availablePrefix(
        downloadedPrefixSize: Long,
        pathLength: Long,
        downloadOffset: Long,
        downloadCompleted: Boolean
    ): Long = if (downloadCompleted) {
        maxOf(downloadedPrefixSize.coerceAtLeast(0L), (pathLength - downloadOffset).coerceAtLeast(0L))
    } else {
        downloadedPrefixSize.coerceAtLeast(0L)
    }

    fun contains(offset: Long, downloadOffset: Long, availablePrefix: Long, pathLength: Long): Boolean {
        if (offset < downloadOffset || availablePrefix <= 0L) return false
        val relativeOffset = offset - downloadOffset
        return relativeOffset < availablePrefix && offset < pathLength
    }

    fun readableByteCount(limit: Long, logicalAvailable: Long, physicalAvailable: Long): Int {
        require(limit > 0L && logicalAvailable >= 0L && physicalAvailable >= 0L)
        return minOf(limit, logicalAvailable, physicalAvailable, Int.MAX_VALUE.toLong()).toInt()
    }
}
