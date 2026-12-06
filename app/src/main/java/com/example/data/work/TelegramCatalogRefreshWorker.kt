package com.example.data.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.data.local.AppDatabase
import com.example.data.telegram.TelegramCatalogSync
import com.example.data.telegram.TelegramClientManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Periodic fallback for Telegram updates missed while NSiO was stopped. */
class TelegramCatalogRefreshWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val database = try {
            AppDatabase.getInstance(applicationContext)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Database unavailable for Telegram refresh", error)
            return@withContext Result.retry()
        }
        val profiles = try {
            database.profileDao().getAllProfilesList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Unable to read profiles for Telegram refresh", error)
            return@withContext Result.retry()
        }
        val targetProfiles = profiles.filter { profile ->
            runCatching {
                database.sourcePlaylistDao().getForProfile(profile.id)
                    .any { it.sourceType.startsWith("TELEGRAM", true) }
            }.getOrDefault(false)
        }
        if (targetProfiles.isEmpty()) return@withContext Result.success()
        var failures = 0
        for (profile in targetProfiles) {
            if (isStopped) return@withContext Result.retry()
            try {
                TelegramCatalogSync.run(applicationContext, database, profile.id)
                if (TelegramClientManager.state.value.stage != TelegramClientManager.AuthStage.READY) failures++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failures++
                Log.w(TAG, "Telegram incremental refresh failed for profile ${profile.id}", error)
            }
        }
        if (failures > 0) Result.retry() else Result.success()
    }
    private companion object { const val TAG = "NSiO.TelegramRefresh" }
}
