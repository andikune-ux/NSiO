package com.example.data.plugin

/**
 * Some CloudStream repositories rebuild an artifact without refreshing plugins.json,
 * so both fileHash and fileSize can be stale. A hash mismatch is tolerated only when
 * the declared size is also absent or different. If the size matches but the hash does
 * not, the file is rejected because it may have been tampered with.
 */
internal object CloudStreamInstallPolicy {
    fun shouldAcceptHashMismatch(declaredFileSize: Long, downloadedBytes: Long): Boolean =
        declaredFileSize <= 0L || declaredFileSize != downloadedBytes
}
