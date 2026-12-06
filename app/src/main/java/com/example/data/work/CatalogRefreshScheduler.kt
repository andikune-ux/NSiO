package com.example.data.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object CatalogRefreshScheduler {
    private const val UNIQUE_WORK_NAME = "nsio_periodic_catalog_refresh"
    private const val STARTUP_WORK_NAME = "nsio_startup_catalog_refresh"
    private const val TELEGRAM_WORK_NAME = "nsio_periodic_telegram_catalog_refresh"
    private const val PREFS = "nsio_catalog_refresh_schedule"
    private const val KEY_LAST_STARTUP_ENQUEUE_AT = "last_startup_enqueue_at"
    private const val STARTUP_COOLDOWN_MILLIS = 6 * 60 * 60 * 1000L

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<CatalogRefreshWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        val workManager = WorkManager.getInstance(context.applicationContext)
        // Startup catalog refreshes used to be enqueued on every fresh app process.
        // The worker also refreshes repositories, plugins and Telegram catalogs, so
        // repeatedly launching it can compete with foreground rendering and playback.
        // Keep the first refresh, then throttle startup-triggered refreshes to one per
        // six hours; the periodic worker remains the safety net.
        val preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastEnqueued = preferences.getLong(KEY_LAST_STARTUP_ENQUEUE_AT, 0L)
        if (lastEnqueued == 0L || now < lastEnqueued || now - lastEnqueued >= STARTUP_COOLDOWN_MILLIS) {
            val startupRequest = OneTimeWorkRequestBuilder<CatalogRefreshWorker>()
                .setConstraints(constraints)
                .setInitialDelay(2, TimeUnit.MINUTES)
                .build()
            workManager.enqueueUniqueWork(
                STARTUP_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                startupRequest
            )
            preferences.edit().putLong(KEY_LAST_STARTUP_ENQUEUE_AT, now).apply()
        }
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
        // Telegram gets a dedicated incremental fallback; other source refreshes stay at 6 hours.
        val telegramRequest = PeriodicWorkRequestBuilder<TelegramCatalogRefreshWorker>(30, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniquePeriodicWork(
            TELEGRAM_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            telegramRequest
        )
    }
}
