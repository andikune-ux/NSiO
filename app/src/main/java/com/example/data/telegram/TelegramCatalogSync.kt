package com.example.data.telegram

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.local.AppDatabase
import com.example.data.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Background reconciliation for saved Telegram channel/group playlists.
 * History is streamed page-by-page so imported media and playlist counts become visible
 * while older messages are still being scanned.
 */
object TelegramCatalogSync {
    data class Progress(
        val running: Boolean = false,
        val activeSource: String = "",
        val completedSources: Int = 0,
        val totalSources: Int = 0,
        val batchesProcessed: Int = 0,
        val mediaDiscovered: Int = 0,
        val status: String = ""
    )

    private const val TAG = "NSiO.TelegramSync"
    private val syncMutex = Mutex()
    private val mutableProgress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = mutableProgress.asStateFlow()

    /** Serialize destructive account reset after any in-flight source sync has finished. */
    suspend fun <T> withAccountReset(block: suspend () -> T): T {
        syncMutex.lock()
        try {
            return block()
        } finally {
            syncMutex.unlock()
        }
    }

    suspend fun run(
        context: Context,
        database: AppDatabase,
        profileId: String,
        onlyPlaylistId: String? = null
    ): Int {
        if (profileId.isBlank() || !TelegramClientManager.isProfileOwner(context, profileId)) return 0
        return syncMutex.withLock {
            mutableProgress.value = Progress(running = true, status = "Menyiapkan refresh Telegram…")
            try {
                runLocked(context, database, profileId, onlyPlaylistId)
            } catch (error: Exception) {
                mutableProgress.value = mutableProgress.value.copy(
                    running = false,
                    status = "Refresh gagal: ${error.localizedMessage ?: error.javaClass.simpleName}"
                )
                throw error
            }
        }
    }

    private suspend fun runLocked(
        context: Context,
        database: AppDatabase,
        profileId: String,
        onlyPlaylistId: String?
    ): Int {
        TelegramClientManager.initialize(context.applicationContext, profileId)
        val ready = withTimeoutOrNull(20_000L) {
            TelegramClientManager.state.first {
                it.stage == TelegramClientManager.AuthStage.READY ||
                    it.stage == TelegramClientManager.AuthStage.ERROR ||
                    it.stage == TelegramClientManager.AuthStage.WAITING_PHONE ||
                    it.stage == TelegramClientManager.AuthStage.WAITING_CODE ||
                    it.stage == TelegramClientManager.AuthStage.WAITING_PASSWORD ||
                    it.stage == TelegramClientManager.AuthStage.NOT_CONFIGURED
            }.stage == TelegramClientManager.AuthStage.READY
        } ?: false
        if (!ready) {
            mutableProgress.value = mutableProgress.value.copy(
                running = false,
                status = "Refresh tidak berjalan karena sesi Telegram belum siap."
            )
            return 0
        }

        var addedTotal = 0
        var totalPlaylists = 0
        val failures = mutableListOf<String>()
        val profile = database.profileDao().getProfileById(profileId) ?: run {
            mutableProgress.value = mutableProgress.value.copy(running = false, status = "Profil Telegram tidak ditemukan.")
            return 0
        }
        for (profile in listOf(profile)) {
            val playlists = database.sourcePlaylistDao().getForProfile(profile.id)
                .filter { it.sourceType.startsWith("TELEGRAM", ignoreCase = true) }
                .filter { onlyPlaylistId == null || it.id == onlyPlaylistId }
            totalPlaylists = playlists.size
            mutableProgress.value = mutableProgress.value.copy(
                totalSources = playlists.size,
                status = if (playlists.isEmpty()) "Tidak ada sumber Telegram untuk diperbarui." else "Menyiapkan ${playlists.size} sumber Telegram…"
            )
            for ((sourceIndex, storedPlaylist) in playlists.withIndex()) {
                var playlist = storedPlaylist
                var batchesProcessed = 0
                val chatId = playlist.url.trim()
                    .removePrefix("telegram://chat/")
                    .substringBefore('/')
                    .substringBefore('?')
                    .toLongOrNull()
                if (chatId == null) {
                    failures += "Playlist '${playlist.name}': ID chat Telegram tidak valid (${playlist.url}). Sumber tidak dihapus."
                    mutableProgress.value = mutableProgress.value.copy(
                        activeSource = playlist.name,
                        completedSources = sourceIndex + 1,
                        status = "ID chat sumber '${playlist.name}' tidak valid; data lama dipertahankan."
                    )
                    continue
                }

                // Refresh the source's canonical Telegram identity before scanning media.
                val sourceChat = kotlinx.coroutines.suspendCancellableCoroutine<TelegramClientManager.TelegramChat?> { continuation ->
                    TelegramClientManager.refreshSourceChat(chatId) { chat ->
                        if (continuation.isActive) continuation.resumeWith(Result.success(chat))
                    }
                }
                if (sourceChat != null) {
                    val sourcePhotoState = context.getSharedPreferences("telegram_source_photo_ids", Context.MODE_PRIVATE)
                    val previousPhotoId = sourcePhotoState.getInt(chatId.toString(), 0)
                    val currentAvatarFile = runCatching {
                        Uri.parse(playlist.thumbnailUrl).let { uri ->
                            if (uri.scheme == "file") uri.path?.let(::File) else null
                        }
                    }.getOrNull()
                    val currentAvatarExists = currentAvatarFile?.isFile == true && currentAvatarFile.length() > 0L
                    var avatarUrl = playlist.thumbnailUrl
                    // Migrate legacy cacheDir avatars before Android or cache cleanup can evict them.
                    if (currentAvatarExists && currentAvatarFile != null) {
                        val legacyProfileDir = File(context.cacheDir, "telegram/profiles").canonicalFile
                        if (runCatching { currentAvatarFile.canonicalFile.parentFile == legacyProfileDir }.getOrDefault(false)) {
                            val permanentDir = File(context.filesDir, "telegram/profiles").apply { mkdirs() }
                            val permanentFile = File(permanentDir, currentAvatarFile.name)
                            runCatching {
                                currentAvatarFile.copyTo(permanentFile, overwrite = true)
                                avatarUrl = Uri.fromFile(permanentFile).toString()
                            }
                        }
                    }
                    // An empty Telegram photo id can be temporary; never erase a still-valid avatar.
                    if (sourceChat.photoFileId > 0 && (sourceChat.photoFileId != previousPhotoId || !currentAvatarExists)) {
                        val downloadedAvatar = kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                            TelegramClientManager.downloadChatPhoto(chatId) { path ->
                                if (continuation.isActive) continuation.resumeWith(Result.success(path))
                            }
                        }
                        val avatarFile = downloadedAvatar?.let(::File)
                        if (avatarFile?.isFile == true && avatarFile.length() > 0L) {
                            val extension = avatarFile.extension.takeIf { it.isNotBlank() } ?: "jpg"
                            val avatarDirectory = File(context.filesDir, "telegram/profiles").apply { mkdirs() }
                            val durableAvatar = File(avatarDirectory, "$chatId.$extension")
                            avatarFile.copyTo(durableAvatar, overwrite = true)
                            TelegramClientManager.deleteDownloadedFile(sourceChat.photoFileId)
                            avatarUrl = Uri.fromFile(durableAvatar).toString()
                            sourcePhotoState.edit().putInt(chatId.toString(), sourceChat.photoFileId).apply()
                        } // Keep the last known avatar when Telegram temporarily cannot provide a replacement.
                    }
                    val canonicalName = sourceChat.title.trim().ifBlank { playlist.name }
                    val canonicalSourceType = when (sourceChat.kind) {
                        "Bot" -> "TELEGRAM_BOT"
                        "Channel" -> "TELEGRAM_CHANNEL"
                        "Grup" -> "TELEGRAM_GROUP"
                        else -> playlist.sourceType
                    }
                    if (playlist.name != canonicalName || playlist.thumbnailUrl != avatarUrl ||
                        playlist.sourceType != canonicalSourceType
                    ) {
                        playlist = playlist.copy(
                            name = canonicalName,
                            thumbnailUrl = avatarUrl,
                            sourceType = canonicalSourceType,
                            updatedAt = System.currentTimeMillis()
                        )
                        database.sourcePlaylistDao().update(playlist)
                    }
                }

                val existing = database.mediaDao().getPlaylistItems(playlist.id).associateBy { it.id }.toMutableMap()
                val pages = Channel<Triple<List<TelegramClientManager.TelegramMedia>, Long, (String?) -> Unit>>(capacity = 1)
                val scanFinished = CompletableDeferred<Pair<String?, Long>>()
                val mediaState = context.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
                // Checkpoints belong to a playlist, not only to a Telegram chat.
                // Multiple NSiO profiles/playlists can reference the same chat but each
                // playlist has independent membership and must receive its own full backfill.
                val checkpointKeys = telegramHistoryCheckpointKeys(playlist.id)
                val checkpointKey = checkpointKeys.checkpoint
                val previousCheckpoint = mediaState.getLong(checkpointKey, 0L)
                // Keep completion state per playlist so another playlist cannot inherit
                // a different playlist's completed-history marker.
                val backfillCompleteKey = checkpointKeys.backfillComplete
                val backfillComplete = mediaState.getBoolean(backfillCompleteKey, false)
                val initialBackfill = !backfillComplete
                val scanCheckpoint = if (initialBackfill) 0L else previousCheckpoint
                TelegramClientManager.loadNewChatMedia(
                    chatId,
                    scanCheckpoint,
                    { page, oldestMessageId, acknowledge ->
                        if (pages.trySend(Triple(page, oldestMessageId, acknowledge)).isFailure) {
                            acknowledge("Antrean penyimpanan halaman Telegram tidak dapat menerima data.")
                        }
                    },
                    { failure, newestMessageId ->
                        scanFinished.complete(failure to newestMessageId)
                        pages.close()
                    }
                )

                var unnamedMediaSequence = existing.values.count {
                    it.caption.isBlank() && it.title.startsWith(playlist.name, ignoreCase = true)
                } + 1

                // Verify candidates one-by-one by exact message ID. GetMessages can omit
                // missing messages and shift result positions, so it is unsafe for deletion decisions.
                // Rotate a bounded window to keep each refresh incremental and eventually revisit all candidates.
                val selectedMessageIds = existing.keys.mapNotNull { it.substringAfterLast(':').toLongOrNull() }.toSet()
                val allUnselectedCandidates = TelegramClientManager.cachedMediaCandidates(chatId)
                    .map { it.messageId }
                    .distinct()
                    .filterNot { it in selectedMessageIds }
                val candidateState = context.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
                val candidateCursorKey = "candidate_verify_cursor_$chatId"
                val previousCandidateCursor = candidateState.getLong(candidateCursorKey, 0L)
                val candidateStart = allUnselectedCandidates.indexOfFirst { it == previousCandidateCursor }
                    .let { if (it < 0) 0 else (it + 1) % allUnselectedCandidates.size.coerceAtLeast(1) }
                val unselectedCandidates = if (allUnselectedCandidates.isEmpty()) emptyList() else
                    (allUnselectedCandidates.drop(candidateStart) + allUnselectedCandidates.take(candidateStart)).take(40)
                var candidateChecked = 0
                var candidateUnavailable = 0
                for (messageId in unselectedCandidates) {
                    val lookup = withTimeoutOrNull(8_000L) {
                        kotlinx.coroutines.suspendCancellableCoroutine<TelegramClientManager.MessageMediaLookup> { continuation ->
                            TelegramClientManager.lookupMessageMedia(chatId, messageId) { result ->
                                if (continuation.isActive) continuation.resumeWith(Result.success(result))
                            }
                        }
                    } ?: TelegramClientManager.MessageMediaLookup(failure = "Pemeriksaan kandidat timeout")
                    when {
                        lookup.confirmedUnavailable -> {
                            if (!TelegramClientManager.removeUnavailableCandidate(context, chatId, messageId)) {
                                failures += "Kandidat pesan $messageId gagal dihapus dari sumber '${playlist.name}'"
                            } else {
                                candidateUnavailable++
                            }
                        }
                        lookup.media != null -> TelegramClientManager.cacheDiscoveredMedia(chatId, listOf(lookup.media))
                        else -> Log.w(TAG, "Kandidat pesan $messageId dipertahankan karena verifikasi gagal: ${lookup.failure}")
                    }
                    candidateChecked++
                    candidateState.edit().putLong(candidateCursorKey, messageId).apply()
                    mutableProgress.value = mutableProgress.value.copy(
                        activeSource = playlist.name,
                        status = "Memeriksa kandidat • $candidateChecked/${unselectedCandidates.size} • $candidateUnavailable tidak tersedia"
                    )
                }

                // Verify selected messages by stable Telegram message ID. Only TDLib's
                // authoritative 404 (or a message that still exists but no longer contains
                // photo/video media) marks an entry unavailable. Network/auth/rate-limit
                // errors preserve the existing playlist row and playback state.
                val verifiedMedia = mutableMapOf<String, TelegramClientManager.TelegramMedia>()
                val selectedRows = existing.entries.mapNotNull { (mediaId, savedItem) ->
                    mediaId.substringAfterLast(':').toLongOrNull()?.let { Triple(mediaId, savedItem, it) }
                }.distinctBy { it.third }
                val selectedCursorKey = "selected_verify_cursor_$chatId"
                val selectedCursor = mediaState.getLong(selectedCursorKey, 0L)
                val selectedStart = selectedRows.indexOfFirst { it.third == selectedCursor }
                    .let { if (it < 0) 0 else (it + 1) % selectedRows.size.coerceAtLeast(1) }
                val selectedRowsToVerify = if (selectedRows.isEmpty()) emptyList() else
                    (selectedRows.drop(selectedStart) + selectedRows.take(selectedStart)).take(40)
                var selectedChecked = 0
                var verifiedCount = 0
                var unavailableCount = 0
                for ((mediaId, savedItem, messageId) in selectedRowsToVerify) {
                    val lookup = withTimeoutOrNull(8_000L) {
                        kotlinx.coroutines.suspendCancellableCoroutine<TelegramClientManager.MessageMediaLookup> { continuation ->
                            TelegramClientManager.lookupMessageMedia(chatId, messageId) { result ->
                                if (continuation.isActive) continuation.resumeWith(Result.success(result))
                            }
                        }
                    } ?: TelegramClientManager.MessageMediaLookup(failure = "Pemeriksaan pesan timeout")
                    when {
                        lookup.confirmedUnavailable -> {
                            val unavailable = savedItem.copy(availabilityStatus = "UNAVAILABLE")
                            if (unavailable != savedItem) {
                                database.mediaDao().updateMedia(unavailable)
                                existing[mediaId] = unavailable
                            }
                            if (!TelegramClientManager.removeUnavailableCandidate(context, chatId, messageId)) {
                                failures += "Kandidat pesan $messageId gagal dibersihkan dari sumber '${playlist.name}'"
                            }
                            unavailableCount++
                        }
                        lookup.media != null -> {
                            verifiedMedia[mediaId] = lookup.media
                            if (savedItem.availabilityStatus != "AVAILABLE") {
                                val available = savedItem.copy(availabilityStatus = "AVAILABLE")
                                database.mediaDao().updateMedia(available)
                                existing[mediaId] = available
                            }
                            verifiedCount++
                        }
                        else -> {
                            Log.w(TAG, "Status media $messageId tidak berubah karena verifikasi gagal: ${lookup.failure}")
                        }
                    }
                    selectedChecked++
                    mediaState.edit().putLong(selectedCursorKey, messageId).apply()
                    mutableProgress.value = mutableProgress.value.copy(
                        activeSource = playlist.name,
                        status = "Memverifikasi media tersimpan • $verifiedCount tersedia • $unavailableCount tidak tersedia • $selectedChecked/${selectedRowsToVerify.size} diperiksa"
                    )
                }

                // Repair metadata only from messages verified as present. Do not replace a
                // valid user title; recover missing title, stream identity and thumbnail.
                for ((mediaId, savedItem) in existing.toMap()) {
                    val thumbnailUri = runCatching { Uri.parse(savedItem.thumbnailUrl) }.getOrNull()
                    val thumbnailMissing = savedItem.thumbnailUrl.isBlank() ||
                        (thumbnailUri?.scheme == "file" &&
                            thumbnailUri.path?.let(::File)?.isFile != true)
                    val legacyFilenameTitle = savedItem.title.substringAfterLast('.').lowercase() in
                        setOf("mp4", "mkv", "webm", "mov", "avi", "m4v")
                    val genericTitle = savedItem.title.isBlank() ||
                        savedItem.title.equals("Video Telegram", true) ||
                        savedItem.title.equals("Foto Telegram", true) ||
                        legacyFilenameTitle
                    val streamReferenceMissing = !savedItem.url.startsWith("telegram://media/", true)
                    if (!thumbnailMissing && !genericTitle && !streamReferenceMissing) continue
                    if (savedItem.availabilityStatus == "UNAVAILABLE") continue

                    val messageId = mediaId.substringAfterLast(':').toLongOrNull() ?: continue
                    val recovered = verifiedMedia[mediaId] ?: continue
                    val previewFileId = recovered.thumbnailFileId.takeIf { it > 0 }
                        ?: recovered.fileId.takeIf { recovered.isPhoto && it > 0 }
                    val recoveredThumbnail = if (thumbnailMissing && previewFileId != null) {
                        downloadTelegramThumbnail(context, mediaId, previewFileId).orEmpty()
                    } else savedItem.thumbnailUrl
                    val extension = resolveTelegramPlaybackFormat(recovered.mimeType).extension
                    val streamUrl = "telegram://media/$chatId/$messageId/${recovered.fileId}.$extension"
                    val extraInfo = "chatId=$chatId&messageId=$messageId&fileId=${recovered.fileId}&mimeType=${recovered.mimeType}&thumbnailFileId=${recovered.thumbnailFileId}"
                    val repairedTitle = if (genericTitle) {
                        recovered.caption.takeIf { it.isNotBlank() }?.lineSequence()?.firstOrNull()?.take(120)
                            ?: recovered.title.ifBlank { savedItem.title }
                    } else savedItem.title
                    val repaired = savedItem.copy(
                        url = streamUrl,
                        extraInfo = extraInfo,
                        title = repairedTitle,
                        caption = savedItem.caption.ifBlank { recovered.caption },
                        thumbnailUrl = recoveredThumbnail
                    )
                    if (repaired != savedItem) {
                        database.mediaDao().updateMedia(repaired)
                        existing[mediaId] = repaired
                    }
                    TelegramClientManager.cacheDiscoveredMedia(chatId, listOf(recovered))
                }

                try {
                    for ((page, oldestMessageId, acknowledge) in pages) {
                        var pagePersistenceFailure: String? = null
                        try {
                            // Candidate metadata is durable and remains separate from playlist membership.
                            TelegramClientManager.cacheDiscoveredMedia(chatId, page)
                            for (media in page) {
                                val id = "telegram:${profile.id}:${media.chatId}:${media.messageId}"
                                val previous = existing[id]
                                try {
                                    if (previous != null) {
                                        var current = previous
                                        // Migrate legacy full-file Telegram entries to progressive playback.
                                        // Only files inside telegram/imported are eligible; manual downloads
                                        // and unrelated file:// media are never touched.
                                        if (!media.isPhoto && isLegacyImportedVideo(context, previous.url)) {
                                            val extension = resolveTelegramPlaybackFormat(media.mimeType).extension
                                            val streamUrl = "telegram://media/${media.chatId}/${media.messageId}/${media.fileId}.$extension"
                                            val migrated = previous.copy(
                                                url = streamUrl,
                                                extraInfo = "chatId=${media.chatId}&messageId=${media.messageId}&fileId=${media.fileId}&mimeType=${media.mimeType}&thumbnailFileId=${media.thumbnailFileId}"
                                            )
                                            // Commit the new stream reference before touching the legacy file.
                                            database.mediaDao().updateMedia(migrated)
                                            current = migrated
                                            // The old local copy is now disposable. The explicit cache
                                            // cleanup migrates any remaining database references before deletion.
                                            Log.i(TAG, "Referensi video Telegram dimigrasikan ke streaming: $id")
                                        }
                                        val currentThumbnailUri = Uri.parse(current.thumbnailUrl)
                                        val currentThumbnailMissing = current.thumbnailUrl.isBlank() ||
                                            (currentThumbnailUri.scheme == "file" &&
                                                currentThumbnailUri.path?.let(::File)?.isFile != true)
                                        val previewFileId = media.thumbnailFileId.takeIf { it > 0 }
                                            ?: media.fileId.takeIf { media.isPhoto && it > 0 }
                                        if (currentThumbnailMissing && previewFileId != null) {
                                            val thumbnail = downloadTelegramThumbnail(context, id, previewFileId)
                                            if (!thumbnail.isNullOrBlank()) {
                                                database.mediaDao().updateThumbnailUrl(id, thumbnail)
                                                current = current.copy(thumbnailUrl = thumbnail)
                                            }
                                        }
                                        // Refresh the Telegram file identity and MIME from the
                                        // current message metadata. Keep a valid user-visible title;
                                        // only repair an empty or generic placeholder title.
                                        val refreshedExtension = resolveTelegramPlaybackFormat(media.mimeType).extension
                                        val refreshedUrl = "telegram://media/${media.chatId}/${media.messageId}/${media.fileId}.${refreshedExtension}"
                                        val refreshedExtraInfo = "chatId=${media.chatId}&messageId=${media.messageId}&fileId=${media.fileId}&mimeType=${media.mimeType}&thumbnailFileId=${media.thumbnailFileId}"
                                        val legacyFilenameTitle = current.title.substringAfterLast('.').lowercase() in
                                            setOf("mp4", "mkv", "webm", "mov", "avi", "m4v")
                                        val genericTitle = current.title.isBlank() ||
                                            current.title.equals("Video Telegram", true) ||
                                            current.title.equals("Foto Telegram", true) ||
                                            legacyFilenameTitle
                                        val refreshedTitle = if (genericTitle) {
                                            media.caption.takeIf { it.isNotBlank() }?.lineSequence()?.firstOrNull()?.take(120)
                                                ?: media.title.ifBlank { current.title }
                                        } else current.title
                                        if (current.url != refreshedUrl || current.extraInfo != refreshedExtraInfo ||
                                            current.title != refreshedTitle || current.caption.isBlank() && media.caption.isNotBlank()) {
                                            val refreshed = current.copy(
                                                url = refreshedUrl,
                                                extraInfo = refreshedExtraInfo,
                                                title = refreshedTitle,
                                                caption = current.caption.ifBlank { media.caption }
                                            )
                                            database.mediaDao().updateMedia(refreshed)
                                            current = refreshed
                                        }
                                        existing[id] = current
                                        continue
                                    }
                                    if (media.fileId <= 0) {
                                        Log.w(TAG, "Media Telegram ${media.messageId} diabaikan karena file ID tidak valid.")
                                        continue
                                    }
                                    val previewFileId = media.thumbnailFileId.takeIf { it > 0 }
                                        ?: media.fileId.takeIf { media.isPhoto && it > 0 }
                                    val thumbnailUrl = previewFileId?.let {
                                        downloadTelegramThumbnail(context, id, it).orEmpty()
                                    } ?: ""
                                    val captionTitle = media.caption.takeIf { it.isNotBlank() }
                                        ?.lineSequence()?.firstOrNull()?.trim()?.take(120)
                                    val title = captionTitle ?: "${playlist.name} ${unnamedMediaSequence++}"
                                    val extension = resolveTelegramPlaybackFormat(media.mimeType).extension
                                    val item = MediaItem(
                                        id = id,
                                        profileId = profile.id,
                                        title = title,
                                        url = "telegram://media/${media.chatId}/${media.messageId}/${media.fileId}.$extension",
                                        thumbnailUrl = thumbnailUrl,
                                        type = if (media.isPhoto) "PHOTO" else "VIDEO",
                                        sourceType = "TELEGRAM",
                                        category = "Telegram",
                                        playlistId = playlist.id,
                                        sourceUrl = playlist.url,
                                        createdAt = media.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                                        extraInfo = "chatId=${media.chatId}&messageId=${media.messageId}&fileId=${media.fileId}&mimeType=${media.mimeType}&thumbnailFileId=${media.thumbnailFileId}",
                                        caption = media.caption
                                    )
                                    database.mediaDao().insertMedia(item)
                                    existing[id] = item
                                    addedTotal++
                                    continue

                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (pagePersistenceFailure == null) {
                                        pagePersistenceFailure = "Pesan ${media.messageId}: ${error.localizedMessage ?: error.javaClass.simpleName}"
                                    }
                                    Log.w(TAG, "Gagal mengimpor/memperbaiki pesan ${media.messageId} dari chat $chatId", error)
                                }
                            }
                            batchesProcessed++
                            mutableProgress.value = mutableProgress.value.copy(
                                activeSource = playlist.name,
                                completedSources = sourceIndex,
                                batchesProcessed = batchesProcessed,
                                mediaDiscovered = addedTotal,
                                status = "Memeriksa ${playlist.name} • batch $batchesProcessed • cursor $oldestMessageId • $addedTotal media baru ditemukan"
                            )
                            // Publish the current count after each page, not after the full history.
                            database.sourcePlaylistDao().updateCount(
                                playlist.id,
                                database.mediaDao().countForPlaylist(playlist.id)
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (pagePersistenceFailure == null) {
                                pagePersistenceFailure = error.localizedMessage ?: error.javaClass.simpleName
                            }
                            throw error
                        } finally {
                            acknowledge(pagePersistenceFailure)
                        }
                    }
                    val (scanFailure, newestMessageId) = scanFinished.await()
                    if (scanFailure != null) {
                        failures += "Playlist '${playlist.name}': $scanFailure"
                        Log.w(TAG, "Refresh chat $chatId tidak selesai: $scanFailure")
                    } else {
                        val editor = mediaState.edit()
                        if (newestMessageId > previousCheckpoint) editor.putLong(checkpointKey, newestMessageId)
                        if (initialBackfill) editor.putBoolean(backfillCompleteKey, true)
                        check(editor.commit()) {
                            "Checkpoint/backfill Telegram untuk '${playlist.name}' gagal disimpan."
                        }
                    }
                    mutableProgress.value = mutableProgress.value.copy(
                        activeSource = playlist.name,
                        completedSources = sourceIndex + 1,
                        batchesProcessed = batchesProcessed,
                        mediaDiscovered = addedTotal,
                        status = "Sumber ${playlist.name} selesai diperiksa"
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val reason = error.localizedMessage ?: error.javaClass.simpleName
                    failures += "Playlist '${playlist.name}': $reason"
                    Log.w(TAG, "Sinkronisasi playlist ${playlist.name} gagal", error)
                }
            }
        }
        if (failures.isNotEmpty()) {
            mutableProgress.value = mutableProgress.value.copy(
                running = false,
                mediaDiscovered = addedTotal,
                status = "Sebagian sumber gagal diperbarui: ${failures.size} sumber. Data lama dipertahankan."
            )
            throw IllegalStateException(
                "Sinkronisasi Telegram belum selesai untuk ${failures.size} sumber. " +
                    failures.take(5).joinToString(" | ")
            )
        }
        mutableProgress.value = mutableProgress.value.copy(
            running = false,
            activeSource = "",
            completedSources = totalPlaylists,
            mediaDiscovered = addedTotal,
            status = "Refresh selesai • $addedTotal media baru ditemukan"
        )
        return addedTotal
    }


    internal fun formatRefreshSummary(target: String, added: Int, totalMedia: Int): String {
        val safeAdded = added.coerceAtLeast(0)
        val safeTotal = totalMedia.coerceAtLeast(0)
        return if (safeAdded > 0) {
            "$target diperbarui: $safeAdded media baru otomatis ditambahkan. Total media tersimpan di playlist: $safeTotal."
        } else {
            "$target sudah diperiksa. Tidak ada media baru sejak checkpoint terakhir. Total media tersimpan di playlist: $safeTotal."
        }
    }

    private fun legacyImportedFile(context: Context, rawUrl: String): File? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        if (uri.scheme != "file") return null
        val file = uri.path?.let(::File) ?: return null
        val importedDir = File(context.filesDir, "telegram/imported")
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
        val canonicalDir = runCatching { importedDir.canonicalFile }.getOrNull() ?: return null
        return canonicalFile.takeIf {
            it.isFile && it.parentFile == canonicalDir && it.length() > 0L
        }
    }

    private fun isLegacyImportedVideo(context: Context, rawUrl: String): Boolean =
        legacyImportedFile(context, rawUrl) != null

    private suspend fun downloadTelegramThumbnail(
        context: Context,
        mediaId: String,
        fileId: Int
    ): String? {
        val downloaded = kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
            TelegramClientManager.downloadThumbnail(fileId) { path ->
                if (continuation.isActive) continuation.resumeWith(Result.success(path))
            }
        } ?: return null
        val source = File(downloaded)
        if (!source.isFile || source.length() <= 0L) return null
        val directory = File(context.filesDir, "telegram/thumbnails").apply { mkdirs() }
        val target = File(directory, "$mediaId.jpg")
        return runCatching {
            if (!target.isFile || target.length() != source.length()) source.copyTo(target, overwrite = true)
            TelegramClientManager.deleteDownloadedFile(fileId)
            Uri.fromFile(target).toString()
        }.getOrNull()
    }

}
