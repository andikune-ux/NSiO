package com.example.player

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File

/**
 * Device-local Media3 cache shared by all remote playback sources.
 * Telegram is fetched in byte ranges; all sources share the same 1 GiB LRU budget.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object DriveMediaCache {
    private const val MAX_CACHE_BYTES = 1024L * 1024L * 1024L // 1 GiB
    private const val CACHE_DIRECTORY = "nsio_drive_media_cache"
    private const val TELEGRAM_CACHE_DIRECTORY = "nsio_telegram_video_cache"

    @Volatile
    private var instance: SimpleCache? = null
    @Volatile
    private var telegramInstance: SimpleCache? = null
    private var activeReaders: Int = 0
    private var maintenanceInProgress: Boolean = false
    private val pendingTelegramCacheKeys = linkedSetOf<String>()

    @Synchronized
    internal fun beginMaintenance(): Boolean {
        if (maintenanceInProgress || activeReaders > 0) return false
        maintenanceInProgress = true
        return true
    }

    @Synchronized
    internal fun endMaintenance() {
        maintenanceInProgress = false
        clearPendingTelegramCacheKeysLocked()
    }

    @Synchronized
    internal fun track(
        dataSource: androidx.media3.datasource.DataSource
    ): androidx.media3.datasource.DataSource = ActiveReadDataSource(dataSource)

    internal fun hasCachedData(cacheKey: String): Boolean = synchronized(this) {
        val activeCache = (if (cacheKey.startsWith("telegram:")) telegramInstance else instance)
            ?: return@synchronized false
        runCatching { activeCache.getCachedSpans(cacheKey).isNotEmpty() }.getOrDefault(false)
    }

    @Synchronized
    internal fun acquireRead(): Boolean {
        if (maintenanceInProgress) return false
        activeReaders++
        return true
    }

    @Synchronized
    internal fun releaseRead() {
        activeReaders = (activeReaders - 1).coerceAtLeast(0)
        if (activeReaders == 0) clearPendingTelegramCacheKeysLocked()
    }

    /**
     * Evict cached media entries without deleting the cache database directory
     * while Media3 may still hold an active SimpleCache instance.
     */
    fun clear(context: Context): Boolean = synchronized(this) {
        // Never mutate/remove cache spans while ExoPlayer is reading them.
        if (activeReaders > 0) return@synchronized false
        val activeCache = instance
        if (activeCache != null) {
            runCatching {
                activeCache.keys.toList().forEach { key -> activeCache.removeResource(key) }
            }.isSuccess
        } else {
            val directory = File(context.applicationContext.cacheDir, CACHE_DIRECTORY)
            !directory.exists() || directory.deleteRecursively()
        }
    }

    /** Remove only one Telegram media cache key after playback has stopped. */
    fun removeTelegramCacheKey(cacheKey: String): Boolean = synchronized(this) {
        if (activeReaders > 0 || maintenanceInProgress) {
            pendingTelegramCacheKeys.add(cacheKey)
            return@synchronized false
        }
        val activeCache = telegramInstance ?: return@synchronized true
        val removed = runCatching { activeCache.removeResource(cacheKey) }.isSuccess
        if (removed) pendingTelegramCacheKeys.remove(cacheKey)
        else pendingTelegramCacheKeys.add(cacheKey)
        removed
    }

    private fun clearPendingTelegramCacheKeysLocked() {
        if (activeReaders > 0 || maintenanceInProgress || pendingTelegramCacheKeys.isEmpty()) return
        val activeCache = telegramInstance
        if (activeCache == null) {
            pendingTelegramCacheKeys.clear()
            return
        }
        pendingTelegramCacheKeys.toList().forEach { key ->
            if (runCatching { activeCache.removeResource(key) }.isSuccess) {
                pendingTelegramCacheKeys.remove(key)
            }
        }
    }

    /**
     * Telegram byte ranges are retained after playback stops so the same video can
     * be replayed from cache. They are removed only by cache eviction, an account
     * reset, or the user clearing app cache.
     */
    internal fun telegramCacheDirectory(context: Context): File =
        File(context.applicationContext.cacheDir, TELEGRAM_CACHE_DIRECTORY)

    fun getTelegram(context: Context): Cache = synchronized(this) {
        check(!maintenanceInProgress) { "Cache Telegram sedang dibersihkan atau direset." }
        telegramInstance ?: SimpleCache(
            telegramCacheDirectory(context),
            // Telegram's dedicated cache remains in cacheDir and is user-clearable,
            // but must never grow without a bound like the old global downloads.
            LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
            StandaloneDatabaseProvider(context.applicationContext)
        ).also { telegramInstance = it }
    }

    fun clearTelegram(context: Context): Boolean = synchronized(this) {
        if (activeReaders > 0) return@synchronized false
        val activeCache = telegramInstance
        if (activeCache != null) {
            runCatching {
                activeCache.keys.toList().forEach { key -> activeCache.removeResource(key) }
            }.isSuccess
        } else {
            val directory = File(context.applicationContext.cacheDir, TELEGRAM_CACHE_DIRECTORY)
            !directory.exists() || directory.deleteRecursively()
        }
    }

    /**
     * Startup-only cleanup for the previous process. Never touch an opened SimpleCache:
     * a player may already be preparing a Telegram item while this background task runs.
     */
    fun clearTelegramForNewProcess(context: Context): Boolean = synchronized(this) {
        if (activeReaders > 0 || maintenanceInProgress || telegramInstance != null) {
            return@synchronized false
        }
        val directory = File(context.applicationContext.cacheDir, TELEGRAM_CACHE_DIRECTORY)
        !directory.exists() || directory.deleteRecursively()
    }

    /** Fully release and remove Telegram cache files during an account reset. */
    fun resetTelegram(context: Context): Boolean = synchronized(this) {
        if (activeReaders > 0 || maintenanceInProgress) return@synchronized false
        maintenanceInProgress = true
        try {
            val activeCache = telegramInstance
            if (activeCache != null) {
                if (runCatching { activeCache.release() }.isFailure) return@synchronized false
                telegramInstance = null
            }
            val directory = File(context.applicationContext.cacheDir, TELEGRAM_CACHE_DIRECTORY)
            !directory.exists() || directory.deleteRecursively()
        } finally {
            maintenanceInProgress = false
            clearPendingTelegramCacheKeysLocked()
        }
    }

    fun get(context: Context): Cache {
        return instance ?: synchronized(this) {
            instance ?: SimpleCache(
                File(context.applicationContext.cacheDir, CACHE_DIRECTORY),
                LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
                StandaloneDatabaseProvider(context.applicationContext)
            ).also { instance = it }
        }
    }
}


@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class ActiveReadDataSource(
    private val delegate: androidx.media3.datasource.DataSource
) : androidx.media3.datasource.DataSource {
    private var leaseHeld = false

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (!DriveMediaCacheLease.acquire()) {
            throw java.io.IOException("Cache media sedang dibersihkan. Coba putar kembali sebentar lagi.")
        }
        leaseHeld = true
        return try {
            delegate.open(dataSpec)
        } catch (error: Throwable) {
            releaseLease()
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        return delegate.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    override fun close() {
        try {
            delegate.close()
        } finally {
            releaseLease()
        }
    }

    private fun releaseLease() {
        if (leaseHeld) {
            leaseHeld = false
            DriveMediaCacheLease.release()
        }
    }
}

/** Narrow bridge keeps lease accounting private to the cache owner. */
private object DriveMediaCacheLease {
    fun acquire(): Boolean = DriveMediaCache.acquireRead()
    fun release() = DriveMediaCache.releaseRead()
}
