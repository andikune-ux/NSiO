package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.StrictMode
import androidx.work.Configuration
import androidx.work.WorkManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import coil.disk.DiskCache
import com.lagradost.cloudstream3.setCloudstreamHttpClient
import com.lagradost.nicehttp.addGenericDns
import com.example.data.work.CatalogRefreshScheduler
import com.example.player.DriveMediaCache
import com.example.player.TelegramPlaybackDiagnostics
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NSiOApplication : Application(), ImageLoaderFactory {
    @Volatile
    private var sharedImageLoader: ImageLoader? = null

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            // Keep poster/avatar bitmaps from consuming a large portion of the
            // app heap on devices that also host TDLib and Media3.
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.08)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_image_cache"))
                    .maxSizeBytes(64L * 1024L * 1024L)
                    .build()
            }
            .crossfade(false)
            .build()
            .also { sharedImageLoader = it }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            // Drop decoded images before the system has to reclaim the process.
            sharedImageLoader?.memoryCache?.clear()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Surface accidental disk/network work on the UI thread during debug
        // sessions without changing release behavior or crashing the app.
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder(StrictMode.getThreadPolicy())
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
        }

        setCloudstreamHttpClient(
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                // Resolve provider hosts through DNS-over-HTTPS to reduce ISP DNS
                // failures or poisoned DNS responses affecting CloudStream plugins.
                .addGenericDns(
                    "https://dns.google/dns-query",
                    listOf("8.8.8.8", "8.8.4.4")
                )
                .build()
        )
        CrashLogStore.install(this)
        TelegramPlaybackDiagnostics.initialize(this)
        invalidateObsoleteTelegramPlaybackCache()

        // WorkManager's AndroidX Startup initializer normally runs before Application.onCreate.
        // Explicitly initialize as a fallback for hosts/tests where that provider is not run.
        try {
            WorkManager.initialize(this, Configuration.Builder().build())
        } catch (_: IllegalStateException) {
            // Already initialized by AndroidX Startup; keep the existing configuration.
        }

        // Enqueuing periodic/one-shot work may touch WorkManager's database.
        // Keep that scheduling off the first UI frame after process startup.
        thread(name = "NSiO-Catalog-Scheduler", isDaemon = true) {
            runCatching {
                CatalogRefreshScheduler.schedule(applicationContext)
            }.onFailure { error ->
                android.util.Log.e(
                    "NSiO.WorkManager",
                    "Gagal menjadwalkan penyegaran katalog; akan dicoba pada proses berikutnya.",
                    error
                )
            }
        }
    }

    /**
     * Older builds cached TDLib byte ranges using relative offsets, which committed
     * the wrong bytes under stable `telegram:` keys. Drop those spans once after
     * upgrading so replay starts from clean cache instead of poisoned spans.
     */
    private fun invalidateObsoleteTelegramPlaybackCache() {
        val preferences = getSharedPreferences("nsio_telegram_cache_revision", MODE_PRIVATE)
        if (preferences.getInt("offset_fix_revision", 0) >= 1) return

        // Cache directory inspection/removal can take time on devices with many
        // Telegram byte-range entries. Never open SimpleCache or enumerate its
        // resources on the main thread during Application startup.
        thread(name = "NSiO-Telegram-Cache-Migration", isDaemon = true) {
            val cleared = runCatching {
                DriveMediaCache.clearTelegramForNewProcess(applicationContext)
            }.onFailure { error ->
                android.util.Log.w(
                    "NSiO.TelegramCache",
                    "Gagal membersihkan cache Telegram lama.",
                    error
                )
            }.getOrDefault(false)

            // Do not mark the migration complete after a failed/busy cleanup.
            // The next process start can safely retry it.
            if (cleared) {
                preferences.edit().putInt("offset_fix_revision", 1).apply()
            } else {
                android.util.Log.w(
                    "NSiO.TelegramCache",
                    "Migrasi cache Telegram ditunda; cache sedang digunakan atau tidak dapat dibersihkan."
                )
            }
        }
    }
}
