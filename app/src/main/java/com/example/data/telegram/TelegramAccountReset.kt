package com.example.data.telegram

import android.content.Context
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.security.TelegramApiCredentialStore
import com.example.data.security.TelegramPinStore
import com.example.player.DriveMediaCache
import com.example.data.download.VideoDownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.coroutines.resume

/**
 * Account cleanup is reserved for an explicit, confirmed Telegram logout.
 * The integration screen's one-time migration gate is non-destructive and never
 * removes a saved TDLib session, credentials, PIN, catalog, or playlist.
 */
object TelegramAccountReset {
    private const val RESET_PREFS = "nsio_telegram_account_reset"
    private const val RESET_KEY = "account_store_v2_completed"
    private val migrationMutex = Mutex()

    private const val LOGOUT_CLEANUP_PENDING_KEY = "logout_confirmed_cleanup_pending"

    suspend fun resetLegacyAccountOnce(context: Context): Boolean {
        migrationMutex.lock()
        try {
            val app = context.applicationContext
            val marker = app.getSharedPreferences(RESET_PREFS, Context.MODE_PRIVATE)
            if (marker.getBoolean(LOGOUT_CLEANUP_PENDING_KEY, false)) {
                val resumed = resetAccountInternal(app, logoutRemote = true)
                if (resumed && !marker.getBoolean(RESET_KEY, false)) {
                    check(marker.edit().putBoolean(RESET_KEY, true).commit()) {
                        "Penanda reset akun Telegram gagal disimpan setelah pemulihan logout."
                    }
                }
                return resumed
            }
            // Opening the integration screen is not consent to reset an account.
            // Preserve any existing TDLib session, credentials, PIN, catalog and playlists.
            // Only a previously confirmed explicit logout may resume destructive cleanup.
            if (!marker.getBoolean(RESET_KEY, false)) {
                check(marker.edit().putBoolean(RESET_KEY, true).commit()) {
                    "Penanda migrasi aman Telegram gagal disimpan."
                }
            }
            return true
        } finally {
            migrationMutex.unlock()
        }
    }

    suspend fun resetAccount(context: Context): Boolean =
        resetAccountInternal(context, logoutRemote = true)

    private suspend fun resetAccountInternal(context: Context, logoutRemote: Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            val app = context.applicationContext
            val marker = app.getSharedPreferences(RESET_PREFS, Context.MODE_PRIVATE)

            fun launchLocalCleanup() {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    var succeeded = runCatching {
                        TelegramCatalogSync.withAccountReset {
                            val database = AppDatabase.getInstance(app)
                            // Stop Telegram-owned download workers before deleting their local files.
                            val telegramDownloads = database.downloadDao().getTelegramDownloads()
                            val downloadManager = VideoDownloadManager.getInstance(app)
                            telegramDownloads.forEach { download ->
                                downloadManager.cancelDownload(download.id)
                                val finalFile = File(download.localPath)
                                val partialFile = File("${download.localPath}.part")
                                check(!partialFile.exists() || partialFile.delete()) {
                                    "File sementara unduhan Telegram gagal dihapus: ${partialFile.name}"
                                }
                                check(!finalFile.exists() || finalFile.delete()) {
                                    "File unduhan Telegram gagal dihapus: ${finalFile.name}"
                                }
                            }
                            database.withTransaction {
                                database.mediaDao().deleteTelegramAccountEntries()
                                database.sourcePlaylistDao().deleteTelegramAccountPlaylists()
                                database.downloadDao().deleteTelegramDownloads()
                            }

                            check(DriveMediaCache.resetTelegram(app)) {
                                "Cache video Telegram masih digunakan. Tutup pemutar terlebih dahulu sebelum reset dilanjutkan."
                            }

                            TelegramApiCredentialStore(app).clearAll()
                            TelegramPinStore.clear(app)

                            val telegramDirectories = listOf(
                                File(app.filesDir, "telegram"),
                                File(app.cacheDir, "telegram"),
                                File(app.cacheDir, "telegram_media_cache"),
                                File(app.cacheDir, "nsio_telegram_video_cache"),
                                File(app.filesDir, "telegram_logs"),
                                File(app.cacheDir, "telegram_logs")
                            )
                            check(telegramDirectories.all { !it.exists() || it.deleteRecursively() }) {
                                "Sebagian folder Telegram tidak berhasil dihapus."
                            }

                            check(app.getSharedPreferences("telegram_source_catalog", Context.MODE_PRIVATE)
                                .edit().clear().commit()) { "Katalog sumber Telegram gagal dibersihkan." }
                            check(app.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
                                .edit().clear().commit()) { "Metadata media Telegram gagal dibersihkan." }
                            check(app.getSharedPreferences("telegram_source_photo_ids", Context.MODE_PRIVATE)
                                .edit().clear().commit()) { "Metadata avatar sumber Telegram gagal dibersihkan." }
                            check(app.getSharedPreferences("telegram_legacy_cache_migration", Context.MODE_PRIVATE)
                                .edit().clear().commit()) { "Status migrasi cache Telegram gagal dibersihkan." }
                            check(app.getSharedPreferences("nsio_telegram_profile_binding", Context.MODE_PRIVATE)
                                .edit().clear().commit()) { "Ikatan profil Telegram gagal dibersihkan." }

                            TelegramClientManager.completeAccountReset()
                            true
                        }
                    }.getOrDefault(false)

                    if (succeeded && logoutRemote) {
                        // Keep this marker until every local cleanup step succeeds. A retry
                        // after a cache/file failure must not attempt a second server logout.
                        if (!marker.edit().remove(LOGOUT_CLEANUP_PENDING_KEY).commit()) {
                            succeeded = false
                        }
                    }
                    if (continuation.isActive) continuation.resume(succeeded)
                }
            }

            if (logoutRemote && marker.getBoolean(LOGOUT_CLEANUP_PENDING_KEY, false)) {
                launchLocalCleanup()
            } else {
                TelegramClientManager.closeForAccountReset(app, logoutRemote) { tdlibClosed ->
                    if (!tdlibClosed) {
                        if (continuation.isActive) continuation.resume(false)
                        return@closeForAccountReset
                    }
                    if (logoutRemote && !marker.edit()
                            .putBoolean(LOGOUT_CLEANUP_PENDING_KEY, true)
                            .commit()) {
                        if (continuation.isActive) continuation.resume(false)
                        return@closeForAccountReset
                    }
                    launchLocalCleanup()
                }
            }
        }
}
