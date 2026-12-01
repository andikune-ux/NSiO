package com.example.data.cache

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.model.MediaItem
import com.example.player.DriveMediaCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Clears disposable media only. Room, PINs, credentials, NSiO profiles,
 * playlists, watch history, plugin installations and user downloads survive.
 */
object AppCacheCleaner {
    suspend fun clear(context: Context): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext

        // Hold a maintenance lease so a new player/preload cannot start between
        // the active-reader check and the cache eviction.
        if (!DriveMediaCache.beginMaintenance()) return@withContext false
        if (!com.example.data.telegram.TelegramClientManager.beginCacheCleanup()) {
            DriveMediaCache.endMaintenance()
            return@withContext false
        }
        try {
            if (!DriveMediaCache.clear(app)) return@withContext false
            if (!DriveMediaCache.clearTelegram(app)) return@withContext false

        val database = AppDatabase.getInstance(app)
        val importedDir = File(app.filesDir, "telegram/imported")
        val legacyTdlibFilesDir = File(app.filesDir, "telegram/tdlib/files")
        val before = database.mediaDao().getAllMediaList()

        // Convert known legacy Telegram file references to stable TDLib stream URLs
        // before deleting their old local copies. Rows without a valid Telegram identity
        // retain their source file and therefore never become broken references.
        database.withTransaction {
            before.forEach { item ->
                val telegramMediaDirectories = listOf(
                    importedDir,
                    legacyTdlibFilesDir,
                    File(app.filesDir, "telegram/thumbnails"),
                    File(app.cacheDir, "telegram/thumbnails")
                )
                val oldTelegramMedia = telegramMediaDirectories.any { pathInside(item.url, it) != null }
                val streamUrl = if (oldTelegramMedia) telegramStreamUrl(item) else null
                val thumbnail = item.thumbnailUrl
                if ((streamUrl != null && streamUrl != item.url) || thumbnail != item.thumbnailUrl) {
                    database.mediaDao().updateMedia(
                        item.copy(url = streamUrl ?: item.url, thumbnailUrl = thumbnail)
                    )
                }
            }
        }

        val after = database.mediaDao().getAllMediaList()
        val savedPlaylists = database.sourcePlaylistDao().getAll()
        val importedProtected = after.mapNotNull { fileInside(it.url, importedDir)?.canonicalPath }.toSet()
        val importedCleared = deleteUnreferencedFiles(importedDir, importedProtected)
        // Old TDLib file paths may still be referenced by media rows that lack
        // enough Telegram identity to be converted to a stream URL. Preserve those
        // exact files; never recursively erase a source that the database still uses.
        val legacyTdlibProtected = after.mapNotNull {
            fileInside(it.url, legacyTdlibFilesDir)?.canonicalPath
        }.toSet()
        val legacyTdlibFilesCleared = deleteUnreferencedFiles(legacyTdlibFilesDir, legacyTdlibProtected)

        // Remove only unreferenced image files. Keep files referenced by either media rows
        // or Telegram source playlists; never blank database thumbnail URLs during cleanup.
        val localImageCacheDirectories = listOf(
            File(app.filesDir, "telegram/thumbnails"),
            File(app.filesDir, "telegram/profiles"),
            File(app.cacheDir, "telegram/thumbnails"),
            File(app.cacheDir, "telegram/profiles")
        )
        val imageCachesCleared = localImageCacheDirectories.all { directory ->
            val protected = (after.flatMap { item ->
                listOfNotNull(pathInside(item.url, directory), pathInside(item.thumbnailUrl, directory))
            } + savedPlaylists.mapNotNull { pathInside(it.thumbnailUrl, directory) })
                .mapNotNull { runCatching { it.canonicalPath }.getOrNull() }.toSet()
            deleteUnreferencedFiles(directory, protected, preservedFilesAreIncomplete = false)
        }

        // The old TDLib files path and this obsolete app cache are disposable.
        // The persistent TDLib database at filesDir/telegram/tdlib/database is untouched.
        val legacyCachesCleared = legacyTdlibFilesCleared &&
            deleteDirectory(File(app.cacheDir, "telegram_media_cache"))
        com.example.data.telegram.TelegramClientManager.invalidateCachedPhotoPaths()

        // New TDLib media files live under cacheDir. TDLib performs its own eviction
        // so its live file database is not raced by recursive filesystem removal.
        val tdlibCacheCleared =
            com.example.data.telegram.TelegramClientManager.clearDisposableStorage(app)

        importedCleared && imageCachesCleared && legacyCachesCleared && tdlibCacheCleared
        } finally {
            com.example.data.telegram.TelegramClientManager.endCacheCleanup()
            DriveMediaCache.endMaintenance()
        }
    }

    private fun telegramStreamUrl(item: MediaItem): String? {
        if (!item.sourceType.equals("TELEGRAM", true)) return null
        val values = item.extraInfo.split('&').mapNotNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) null else part.substring(0, separator) to part.substring(separator + 1)
        }.toMap()
        val chatId = values["chatId"]?.toLongOrNull() ?: return null
        val messageId = values["messageId"]?.toLongOrNull() ?: return null
        val fileId = values["fileId"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val extension = when (values["mimeType"]?.lowercase()) {
            "video/webm" -> "webm"
            "video/x-matroska" -> "mkv"
            "video/quicktime" -> "mov"
            "video/x-msvideo" -> "avi"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "mp4"
        }
        return "telegram://media/" + chatId + "/" + messageId + "/" + fileId + "." + extension
    }

    private fun pathInside(rawUri: String, directory: File): File? {
        if (rawUri.isBlank()) return null
        val candidate = runCatching {
            val uri = Uri.parse(rawUri)
            if (uri.scheme != "file") null else uri.path?.let(::File)?.canonicalFile
        }.getOrNull() ?: return null
        val root = runCatching { directory.canonicalFile }.getOrNull() ?: return null
        return candidate.takeIf { it.path.startsWith(root.path + File.separator) }
    }

    private fun fileInside(rawUri: String, directory: File): File? =
        pathInside(rawUri, directory)?.takeIf { it.isFile }

    private fun isTelegramCacheUri(rawUri: String, context: Context): Boolean {
        val directories = listOf(
            File(context.filesDir, "telegram/thumbnails"),
            File(context.filesDir, "telegram/profiles"),
            File(context.cacheDir, "telegram/thumbnails"),
            File(context.cacheDir, "telegram/profiles")
        )
        return directories.any { pathInside(rawUri, it) != null }
    }

    private fun deleteUnreferencedFiles(
        directory: File,
        protectedPaths: Set<String>,
        preservedFilesAreIncomplete: Boolean = true
    ): Boolean {
        if (!directory.exists()) return true
        var success = true
        directory.walkBottomUp().forEach { file ->
            if (file.isFile) {
                val canonical = runCatching { file.canonicalPath }.getOrNull()
                if (canonical != null && canonical !in protectedPaths && !file.delete()) success = false
            } else if (file.isDirectory && file != directory && file.list()?.isEmpty() == true) {
                if (!file.delete()) success = false
            }
        }
        if (directory.exists() && directory.list()?.isEmpty() == true && !directory.delete()) success = false
        val root = runCatching { directory.canonicalPath + File.separator }.getOrNull()
        if (preservedFilesAreIncomplete && root != null &&
            protectedPaths.any { it.startsWith(root) && File(it).exists() }
        ) {
            // For legacy media, report partial cleanup when a source file must remain.
            // Referenced avatars and thumbnails are intentionally retained, not a failure.
            success = false
        }
        return success
    }

    private fun deleteDirectory(directory: File): Boolean {
        if (!directory.exists()) return true
        return runCatching { directory.deleteRecursively() }.getOrDefault(false)
    }
}
