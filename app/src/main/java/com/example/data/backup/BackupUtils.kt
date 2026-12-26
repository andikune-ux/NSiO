package com.example.data.backup

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.model.MediaItem
import com.example.data.model.Profile
import com.example.data.model.ProfileSettings
import com.example.data.model.SourcePlaylist
import com.example.data.plugin.PluginManager
import com.example.data.security.PinVault
import com.example.tiktok.TikTodLocalStore
import com.example.tiktok.TikTodFeedPolicy
import java.net.URI
import java.util.UUID
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class BackupResult(
    val isSuccess: Boolean,
    val filePath: String = "",
    val message: String = ""
)

object BackupUtils {

    internal const val MAX_PROFILE_AVATAR_BYTES = 8 * 1024 * 1024

    internal fun isProfileAvatarBase64WithinLimit(encoded: String): Boolean =
        encoded.length <= ((MAX_PROFILE_AVATAR_BYTES + 2) / 3) * 4

    /** Profile-owned presentation settings may only follow the same stable profile identity. */
    internal fun shouldRestoreProfileScopedSettings(sourceProfileId: String, targetProfileId: String): Boolean =
        sourceProfileId.isNotBlank() && targetProfileId.isNotBlank() && sourceProfileId == targetProfileId

    internal fun sanitizeTikTodPreferencesForBackup(
        preferences: JSONObject,
        telegramMediaIds: Set<String>,
        telegramPlaylistIds: Set<String>
    ): JSONObject = JSONObject(preferences.toString()).apply {
        if (optString("lastVideoId") in telegramMediaIds) put("lastVideoId", "")
        listOf("knownVideos", "newVideos").forEach { key ->
            val original = optJSONArray(key) ?: return@forEach
            put(key, JSONArray().apply {
                for (index in 0 until original.length()) {
                    val mediaId = original.optString(index)
                    if (mediaId.isNotBlank() && mediaId !in telegramMediaIds) put(mediaId)
                }
            })
        }
        val jedagIds = optJSONArray("jedagJedugPlaylistIds")
        if (jedagIds != null) {
            put("jedagJedugPlaylistIds", JSONArray().apply {
                for (index in 0 until jedagIds.length()) {
                    val playlistId = jedagIds.optString(index)
                    if (playlistId.isNotBlank() && playlistId !in telegramPlaylistIds) put(playlistId)
                }
            })
        }
        val histories = optJSONArray("recentlyWatched")
        if (histories != null) {
            put("recentlyWatched", JSONArray().apply {
                for (index in 0 until histories.length()) {
                    val history = histories.optJSONObject(index) ?: continue
                    val collection = history.optString("collectionKey")
                    if (collection.contains("telegram", ignoreCase = true)) continue
                    val videos = history.optJSONArray("videos") ?: continue
                    val safeVideos = JSONArray()
                    for (videoIndex in 0 until videos.length()) {
                        val video = videos.optJSONObject(videoIndex) ?: continue
                        val mediaId = video.optString("mediaId")
                        if (mediaId.isNotBlank() && mediaId !in telegramMediaIds) safeVideos.put(video)
                    }
                    if (safeVideos.length() > 0) {
                        put(JSONObject().put("collectionKey", collection).put("videos", safeVideos))
                    }
                }
            })
        }
    }

    // Keys that should never be exported in portable backups for security
    val nonTransferableKeys = listOf(
        "biometric_key",
        "auth_token",
        "access_token",
        "google_id_token",
        "internal_device_id"
    )


    internal fun isTelegramPlaylistForBackup(playlist: SourcePlaylist): Boolean =
        isTelegramSourceReference(playlist.sourceType, playlist.url)

    private fun isTelegramSourceUrl(value: String): Boolean {
        val normalized = value.trim()
        if (normalized.startsWith("telegram://", true) || normalized.startsWith("tg://", true)) return true
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        return host == "t.me" || host.endsWith(".t.me") ||
            host == "telegram.me" || host.endsWith(".telegram.me")
    }

    internal fun isTelegramSourceReference(
        sourceType: String,
        url: String,
        sourceUrl: String = "",
        extraInfo: String = "",
        playlistId: String = "",
        telegramPlaylistIds: Set<String> = emptySet()
    ): Boolean {
        if (sourceType.startsWith("TELEGRAM", ignoreCase = true)) return true
        if (playlistId.isNotBlank() && playlistId in telegramPlaylistIds) return true
        if (isTelegramSourceUrl(url) || isTelegramSourceUrl(sourceUrl)) return true
        val metadataKeys = extraInfo.split('&').map { it.substringBefore('=').trim().lowercase() }.toSet()
        return ("chatid" in metadataKeys || "chat_id" in metadataKeys) &&
            ("messageid" in metadataKeys || "message_id" in metadataKeys || "fileid" in metadataKeys || "file_id" in metadataKeys)
    }

    internal fun isTelegramMediaForBackup(
        item: MediaItem,
        telegramPlaylistIds: Set<String> = emptySet()
    ): Boolean = isTelegramSourceReference(
        sourceType = item.sourceType,
        url = item.url,
        sourceUrl = item.sourceUrl,
        extraInfo = item.extraInfo,
        playlistId = item.playlistId,
        telegramPlaylistIds = telegramPlaylistIds
    )

    private fun safeFolderName(name: String): String =
        name.trim().replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim('_', '.', ' ').ifBlank { "Profil" }.take(64)

    private fun readProfileAvatarBytes(context: Context, avatar: String): ByteArray? {
        if (avatar.isBlank()) return null
        return runCatching {
            val bytes = when {
                avatar.startsWith("content://") -> context.contentResolver.openInputStream(Uri.parse(avatar))?.use { it.readBytes() }
                avatar.startsWith("file://") -> File(Uri.parse(avatar).path ?: return null).takeIf { it.isFile }?.readBytes()
                else -> null
            }
            bytes?.takeIf { it.isNotEmpty() && it.size <= 8 * 1024 * 1024 }
        }.getOrNull()
    }

    private fun canonicalMediaIdentity(item: MediaItem): String {
        val candidates = listOf(item.url, item.sourceUrl, item.thumbnailUrl).filter(String::isNotBlank)
        for (raw in candidates) {
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: continue
            val host = uri.host?.lowercase().orEmpty()
            if (host.endsWith("google.com") || host.endsWith("googleusercontent.com")) {
                val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
                val marker = segments.indexOfFirst { it in setOf("file", "d", "folders", "document", "spreadsheets", "presentation") }
                if (marker >= 0 && marker + 1 < segments.size) return "drive:" + segments[marker + 1]
                val id = uri.rawQuery.orEmpty().split('&').firstOrNull { it.substringBefore('=') == "id" }
                    ?.substringAfter('=', "").orEmpty()
                if (id.isNotBlank()) return "drive:" + java.net.URLDecoder.decode(id, "UTF-8")
            }
        }
        val uri = runCatching { URI(item.url.trim()) }.getOrNull()
        if (uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
            val port = if (uri.port == 80 || uri.port == 443) -1 else uri.port
            return "url:" + URI(uri.scheme.lowercase(), uri.userInfo, uri.host.lowercase(), port,
                uri.path?.ifBlank { "/" } ?: "/", uri.query, null).toString()
        }
        return "url:" + item.url.trim()
    }

    /**
     * Membuat satu backup per profil. File terenkripsi memakai PIN profil yang sudah
     * diverifikasi oleh sesi aktif; PIN tidak pernah ditulis sebagai teks biasa.
     */
    suspend fun createProfileBackup(
        context: Context,
        profile: Profile,
        settings: ProfileSettings?,
        mediaList: List<MediaItem>,
        sourcePlaylists: List<SourcePlaylist>,
        profilePin: String,
        avatarAssignments: Map<String, String>,
        storageRootOverride: File? = null
    ): BackupResult = withContext(Dispatchers.IO) {
        try {
            require(!profile.isPinEnabled || profilePin.matches(Regex("\\d{4}|\\d{6}"))) {
                "PIN profil tidak dapat dibaca. Backup dibatalkan agar file tidak dibuat tanpa perlindungan."
            }
            val profilePlaylists = sourcePlaylists.filter { it.profileId == profile.id }
            val telegramPlaylistIds = profilePlaylists
                .filter(::isTelegramPlaylistForBackup)
                .mapTo(hashSetOf()) { it.id }
            val profileItems = mediaList.filter { it.profileId == profile.id }
            val profileMedia = profileItems.filterNot { isTelegramMediaForBackup(it, telegramPlaylistIds) }
            val exportPlaylists = profilePlaylists.filterNot(::isTelegramPlaylistForBackup)
            val telegramMediaIds = profileItems
                .filter { isTelegramMediaForBackup(it, telegramPlaylistIds) }
                .flatMapTo(hashSetOf()) { item ->
                    listOf(item.id, TikTodFeedPolicy.assignmentKey(item), canonicalMediaIdentity(item))
                }
            val tikTodPreferences = sanitizeTikTodPreferencesForBackup(
                TikTodLocalStore(context).exportProfilePreferences(profile.id, profileMedia.map { it.id }.toSet()),
                telegramMediaIds,
                telegramPlaylistIds
            )
            val payload = JSONObject().apply {
                put("backupType", "PROFILE_BACKUP")
                put("version", 6)
                put("createdAt", System.currentTimeMillis())
                put("sourceProfileName", profile.name)
                val avatarBytes = readProfileAvatarBytes(context, profile.avatarEmoji)
                put("profile", JSONObject().apply {
                    put("id", profile.id)
                    put("name", profile.name)
                    put("avatarEmoji", profile.avatarEmoji.takeUnless { it.startsWith("content://") || it.startsWith("file://") }.orEmpty())
                    put("avatarImageBase64", avatarBytes?.let { Base64.encodeToString(it, Base64.NO_WRAP) }.orEmpty())
                })
                settings?.takeIf { it.profileId == profile.id }?.let { setting ->
                    put("settings", JSONObject().apply {
                        put("language", setting.language)
                        put("themeMode", setting.themeMode)
                        put("displayMode", setting.displayMode)
                        put("gridColumns", setting.gridColumns)
                        put("gridColumnsPhone", setting.gridColumnsPhone)
                        put("gridColumnsTv", setting.gridColumnsTv)
                    })
                }
                put("mediaItems", JSONArray().apply {
                    profileMedia.forEach { m ->
                        put(JSONObject().apply {
                            put("id", m.id); put("title", m.title); put("url", m.url)
                            put("thumbnailUrl", m.thumbnailUrl); put("type", m.type)
                            put("sourceType", m.sourceType); put("category", m.category)
                            put("playlistId", m.playlistId); put("sourceUrl", m.sourceUrl)
                            put("pluginId", m.pluginId); put("repositoryId", m.repositoryId)
                            put("durationMs", m.durationMs); put("progressMs", m.progressMs)
                            put("lastWatchedAt", m.lastWatchedAt); put("isFavorite", m.isFavorite)
                            put("createdAt", m.createdAt); put("extraInfo", m.extraInfo)
                            put("caption", m.caption)
                        })
                    }
                })
                put("sourcePlaylists", JSONArray().apply {
                    exportPlaylists.forEach { playlist ->
                        put(JSONObject().apply {
                            put("id", playlist.id); put("name", playlist.name); put("url", playlist.url)
                            put("sourceType", playlist.sourceType); put("createdAt", playlist.createdAt)
                            put("updatedAt", playlist.updatedAt)
                            put("itemCount", playlist.itemCount)
                            put("thumbnailUrl", playlist.thumbnailUrl)
                        })
                    }
                })
                // Export only Avatar ownership relationships, not profile IDs or preferences.
                val ownedAssignmentKeys = profileMedia.flatMap { item ->
                    listOf(item.id, TikTodFeedPolicy.assignmentKey(item), canonicalMediaIdentity(item))
                }.toSet()
                put("avatarAssignments", JSONObject().apply {
                    avatarAssignments.forEach { (mediaKey, avatarId) ->
                        if (mediaKey in ownedAssignmentKeys && avatarId.isNotBlank()) put(mediaKey, avatarId)
                    }
                })
                put("tikTodPreferences", tikTodPreferences)
                put("tikTodEngagement", TikTodLocalStore(context).exportMediaEngagement(profileMedia.map { it.id }.toSet()))
                val catalogPrefs = context.getSharedPreferences("nsio_catalog_preferences", Context.MODE_PRIVATE)
                val pluginOrderPrefs = context.getSharedPreferences("nsio_cloudstream_plugin_order", Context.MODE_PRIVATE)
                put("profilePreferences", JSONObject().apply {
                    put("homeFilter", catalogPrefs.getString("home_filter_${profile.id}", "ALL") ?: "ALL")
                    put("homeSort", catalogPrefs.getString("home_sort_${profile.id}", "RECENT") ?: "RECENT")
                    val order = pluginOrderPrefs.getString("plugin_order_${profile.id}", null)
                    if (!order.isNullOrBlank()) {
                        runCatching { put("cloudStreamPluginOrder", JSONArray(order)) }
                    }
                })
                put("cloudStreamBackup", PluginManager.getInstance(context).exportBackupData())
                // Telegram credentials and TDLib session are application-global.
                // Profile backups must never copy or rebind the device-wide Telegram login.
            }
            val fileContent = if (profile.isPinEnabled) {
                ProfileBackupCrypto.encrypt(payload.toString(), profilePin)
            } else payload.toString(2)
            require(fileContent.length <= 64 * 1024 * 1024) {
                "Backup melebihi batas 64 MB. Kurangi data sumber atau pisahkan backup."
            }

            val profileFolder = safeFolderName(profile.name)
            val fileName = "${profile.id.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json"
            val roots = buildList {
                if (storageRootOverride != null) {
                    add(storageRootOverride)
                } else {
                    if (BackupAmanManager.hasStorageAccess(context)) {
                        add(File(Environment.getExternalStorageDirectory(), "NSiO/Backup Profil"))
                    }
                    add(File(context.getExternalFilesDir(null) ?: context.filesDir, "NSiO/Backup Profil"))
                    add(File(context.filesDir, "NSiO/Backup Profil"))
                }
            }.distinctBy { it.absolutePath }

            var saved: File? = null
            var lastError: Exception? = null
            for (root in roots) {
                try {
                    val directory = File(root, profileFolder)
                    val previousDirectory = root.listFiles()?.firstOrNull { candidate ->
                        candidate.isDirectory && candidate.name != profileFolder &&
                            File(candidate, fileName).isFile
                    }
                    if (!directory.exists() && previousDirectory != null) {
                        val previousContents = previousDirectory.listFiles().orEmpty()
                        val containsOnlyThisProfileBackup = previousContents.all {
                            it.name == fileName || it.name == fileName + ".tmp"
                        }
                        if (containsOnlyThisProfileBackup) {
                            // Rename the existing profile folder when it belongs only to this profile.
                            previousDirectory.renameTo(directory)
                        }
                    }
                    if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                        throw IllegalStateException("Folder backup tidak dapat dibuat.")
                    }
                    val target = File(directory, fileName)
                    val temporary = File(directory, fileName + ".tmp")
                    temporary.writeText(fileContent, Charsets.UTF_8)
                    require(temporary.isFile && temporary.length() > 0L) { "File sementara backup kosong." }
                    if (target.exists() && !target.delete()) throw IllegalStateException("Backup lama tidak dapat ditimpa.")
                    if (!temporary.renameTo(target)) {
                        target.writeText(fileContent, Charsets.UTF_8)
                        temporary.delete()
                    }
                    require(target.isFile && target.length() > 0L) { "File backup gagal disimpan." }
                    // A renamed profile keeps the same stable file identity; remove its old
                    // copy from a previous name folder only after the new file is verified.
                    root.listFiles()?.filter { it.isDirectory }?.forEach { oldDirectory ->
                        val oldCopy = File(oldDirectory, fileName)
                        if (oldCopy.absolutePath != target.absolutePath && oldCopy.isFile) {
                            oldCopy.delete()
                            if (oldDirectory.listFiles().isNullOrEmpty()) oldDirectory.delete()
                        }
                    }
                    saved = target
                    break
                } catch (e: Exception) { lastError = e }
            }
            val file = saved ?: throw IllegalStateException("Semua lokasi penyimpanan backup gagal digunakan.", lastError)
            BackupResult(true, file.absolutePath,
                "Backup Profil '${profile.name}' berhasil diperbarui (${profileMedia.size} video/link).")
        } catch (e: Exception) {
            BackupResult(false, message = "Gagal membuat backup profil: ${e.localizedMessage}")
        }
    }

    /**
     * Backup Aman (Full Backup): satu file TXT berisi pengaturan, ringkasan data,
     * dan blok JSON untuk restore. Logika ada di BackupAmanManager.
     * Lokasi: /sdcard/NSiO/backup aman/ (fallback: folder app)
     */
    suspend fun createFullBackup(context: Context, database: AppDatabase): BackupResult {
        return BackupAmanManager.createBackupAman(context, database)
    }

    /**
     * Restore database and settings from any backup JSON file.
     */
    private fun validateBackupRoot(root: JSONObject, backupType: String) {
        require(backupType == "FULL_BACKUP_AMAN" || backupType == "PROFILE_BACKUP") {
            "Jenis file backup tidak didukung."
        }
        val version = root.optInt("version", 1)
        require(version in 1..6) { "Versi backup $version belum didukung aplikasi ini." }
        val media = root.optJSONArray("mediaItems")
            ?: throw IllegalArgumentException("Backup tidak memiliki daftar media.")
        require(media.length() <= 50_000) { "Backup berisi terlalu banyak item media." }
        if (backupType == "FULL_BACKUP_AMAN") {
            val profiles = root.optJSONArray("profiles")
                ?: throw IllegalArgumentException("Backup penuh tidak memiliki daftar profil.")
            require(profiles.length() in 1..100) { "Jumlah profil dalam backup tidak valid." }
            require(root.optJSONArray("settings") != null) {
                "Backup penuh tidak memiliki pengaturan profil."
            }
        } else {
            require(root.optString("sourceProfileName").isNotBlank() || root.optJSONObject("profile") != null) {
                "Backup profil tidak memiliki identitas sumber."
            }
        }
        val telegramPlaylistIds = root.optJSONArray("sourcePlaylists")?.let { playlists ->
            buildSet {
                for (index in 0 until playlists.length()) {
                    val playlist = playlists.optJSONObject(index) ?: continue
                    if (isTelegramSourceReference(playlist.optString("sourceType"), playlist.optString("url"))) {
                        playlist.optString("id").takeIf(String::isNotBlank)?.let(::add)
                    }
                }
            }
        }.orEmpty()
        val seenIds = HashSet<String>(media.length())
        for (index in 0 until media.length()) {
            val item = media.optJSONObject(index)
                ?: throw IllegalArgumentException("Item media ke-${index + 1} tidak valid.")
            if (isTelegramSourceReference(
                    item.optString("sourceType"), item.optString("url"),
                    item.optString("sourceUrl"), item.optString("extraInfo"),
                    item.optString("playlistId"), telegramPlaylistIds
                )) continue
            val id = item.optString("id").trim()
            val profileId = item.optString("profileId").trim()
            val title = item.optString("title").trim()
            val url = item.optString("url").trim()
            require(id.isNotEmpty() && title.isNotEmpty() && url.isNotEmpty()) {
                "Item media ke-${index + 1} memiliki identitas atau URL kosong."
            }
            require(seenIds.add(id)) { "Backup memiliki ID media duplikat: $id" }
            require(item.optLong("progressMs", 0L) >= 0L && item.optLong("durationMs", 0L) >= 0L) {
                "Durasi atau posisi tontonan item ke-${index + 1} tidak valid."
            }
        }
    }

    suspend fun restoreAsNewProfile(context: Context, database: AppDatabase, jsonContent: String, backupPin: String = ""): BackupResult = withContext(Dispatchers.IO) {
        var createdProfileId: String? = null
        try {
            require(jsonContent.length <= 64 * 1024 * 1024) { "File backup melebihi batas 64 MB." }
            val outer = JSONObject(BackupAmanManager.extractJson(jsonContent))
            val encrypted = ProfileBackupCrypto.isEncrypted(outer)
            val root = if (encrypted) JSONObject(ProfileBackupCrypto.decrypt(outer, backupPin)) else outer
            require(root.optString("backupType") == "PROFILE_BACKUP") { "File bukan backup profil tunggal." }
            val identity = root.optJSONObject("profile") ?: throw IllegalArgumentException("Identitas profil tidak ditemukan di backup.")
            val sourceId = identity.optString("id").trim()
            val name = identity.optString("name").trim()
            require(sourceId.isNotBlank() && name.isNotBlank()) { "Identitas profil pada backup tidak lengkap." }
            require(!encrypted || backupPin.matches(Regex("\\d{4}|\\d{6}"))) { "PIN backup harus 4 atau 6 digit." }
            val dao = database.profileDao()
            require(dao.getProfileById(sourceId) == null) { "Profil asal sudah ada. Pilih profil tersebut untuk memulihkan backup tanpa membuat duplikat." }
            val avatar = identity.optString("avatarEmoji", "👤").ifBlank { "👤" }
            val profile = Profile(
                id = sourceId,
                name = name,
                avatarEmoji = avatar,
                // The backup PIN only decrypts the file; it is never imported as a profile PIN.
                // A newly restored profile starts without a login PIN and can be secured separately.
                pin = "",
                isPinEnabled = false,
                isDefault = false,
                createdAt = identity.optLong("createdAt", System.currentTimeMillis())
            )
            database.withTransaction {
                dao.insertProfile(profile)
                val settings = ProfileSettings(profileId = sourceId)
                dao.insertSettings(settings.copy(serverPin = PinVault.encrypt(context, settings.serverPin)))
            }
            createdProfileId = sourceId
            val restored = restoreFromFile(context, database, jsonContent, sourceId, backupPin)
            if (!restored.isSuccess) {
                database.withTransaction {
                    dao.deleteSettings(sourceId)
                    dao.getProfileById(sourceId)?.let { dao.deleteProfile(it) }
                }
                createdProfileId = null
            }
            restored
        } catch (e: Exception) {
            createdProfileId?.let { id ->
                runCatching {
                    val dao = database.profileDao()
                    database.withTransaction {
                        dao.deleteSettings(id)
                        dao.getProfileById(id)?.let { dao.deleteProfile(it) }
                    }
                }
            }
            BackupResult(false, message = "Gagal memulihkan backup: ${e.localizedMessage}")
        }
    }

    suspend fun restoreFromFile(context: Context, database: AppDatabase, jsonContent: String, currentProfileId: String, backupPin: String = ""): BackupResult = withContext(Dispatchers.IO) {
        var createdAvatarFile: File? = null
        var databaseCommitted = false
        try {
            require(jsonContent.length <= 64 * 1024 * 1024) { "File backup melebihi batas 64 MB." }
            val outer = JSONObject(BackupAmanManager.extractJson(jsonContent))
            val root = if (ProfileBackupCrypto.isEncrypted(outer)) {
                JSONObject(ProfileBackupCrypto.decrypt(outer, backupPin))
            } else outer
            val backupType = root.optString("backupType", "UNKNOWN")
            validateBackupRoot(root, backupType)
            val restoreProfileIdentityMatches = shouldRestoreProfileScopedSettings(
                root.optJSONObject("profile")?.optString("id").orEmpty(), currentProfileId
            )
            var pendingProfilePreferences: JSONObject? = null
            var pendingTikTodAssignments: Map<String, String> = emptyMap()
            var pendingConfirmedAvatarAssignmentKeys: Set<String> = emptySet()
            var pendingTikTodPreferences: JSONObject? = null
            var pendingTikTodEngagement: JSONArray? = null
            var pendingMediaIdMapping: Map<String, String> = emptyMap()
            var pendingPlaylistIdMapping: Map<String, String> = emptyMap()
            var pendingJedagJedugPlaylistIds: Set<String>? = null
            val result = database.withTransaction {
                val profileDao = database.profileDao()
                val mediaDao = database.mediaDao()

                if (backupType == "FULL_BACKUP_AMAN") {
                // Restore all profiles
                val profArr = root.optJSONArray("profiles")
                if (profArr != null) {
                    val credentialsExcluded = root.optBoolean("securityCredentialsExcluded", false)
                    var hasDefaultProfile = profileDao.getAllProfilesList().any { it.isDefault }
                    for (i in 0 until profArr.length()) {
                        val p = profArr.getJSONObject(i)
                        val profileId = p.getString("id")
                        val existing = profileDao.getProfileById(profileId)
                        val makeDefault = existing?.isDefault ?: (p.optBoolean("isDefault", false) && !hasDefaultProfile)
                        profileDao.insertProfile(
                            Profile(
                                id = profileId,
                                name = p.getString("name"),
                                avatarEmoji = p.optString("avatarEmoji", "🎬"),
                                pin = if (credentialsExcluded) PinVault.encrypt(context, existing?.pin.orEmpty()) else PinVault.encrypt(context, p.optString("pin", "")),
                                isPinEnabled = if (credentialsExcluded) existing?.isPinEnabled ?: false else p.optBoolean("isPinEnabled", false),
                                isDefault = makeDefault,
                                createdAt = existing?.createdAt ?: p.optLong("createdAt", System.currentTimeMillis())
                            )
                        )
                        if (makeDefault) hasDefaultProfile = true
                    }
                }

                // Restore all settings
                val settArr = root.optJSONArray("settings")
                if (settArr != null) {
                    for (i in 0 until settArr.length()) {
                        val s = settArr.getJSONObject(i)
                        val profileId = s.getString("profileId")
                        val existingSettings = profileDao.getSettings(profileId)
                        val credentialsExcluded = root.optBoolean("securityCredentialsExcluded", false)
                        profileDao.insertSettings(
                            ProfileSettings(
                                profileId = profileId,
                                language = s.optString("language", "ID"),
                                themeMode = s.optString("themeMode", "DARK"),
                                displayMode = s.optString("displayMode", "TV"),
                                gridColumns = s.optInt("gridColumns", 4).coerceIn(1, 8),
                            gridColumnsPhone = s.optInt("gridColumnsPhone", 2).coerceIn(1, 8),
                            gridColumnsTv = s.optInt("gridColumnsTv", 4).coerceIn(1, 8),
                                serverPin = if (credentialsExcluded) {
                                    existingSettings?.serverPin?.let { PinVault.encrypt(context, it) }
                                        ?: PinVault.encrypt(context, ProfileSettings(profileId = profileId).serverPin)
                                } else {
                                    PinVault.encrypt(context, s.optString("serverPin", ""))
                                }
                            )
                        )
                    }
                }

                // Restore all media items
                val mediaArr = root.optJSONArray("mediaItems")
                if (mediaArr != null) {
                    val restoredItems = mutableListOf<MediaItem>()
                    val existingTelegramPlaylistIds = buildSet {
                        database.sourcePlaylistDao().getAll()
                            .filter(::isTelegramPlaylistForBackup)
                            .forEach { add(it.id) }
                        root.optJSONArray("sourcePlaylists")?.let { playlists ->
                            for (index in 0 until playlists.length()) {
                                val playlist = playlists.optJSONObject(index) ?: continue
                                if (isTelegramSourceReference(playlist.optString("sourceType"), playlist.optString("url"))) {
                                    playlist.optString("id").takeIf(String::isNotBlank)?.let(::add)
                                }
                            }
                        }
                    }
                    for (i in 0 until mediaArr.length()) {
                        val m = mediaArr.getJSONObject(i)
                        val restoredItem = MediaItem(
                                id = m.getString("id"),
                                profileId = m.getString("profileId"),
                                title = m.getString("title"),
                                url = m.getString("url"),
                                thumbnailUrl = m.optString("thumbnailUrl", ""),
                                type = m.optString("type", "VIDEO"),
                                sourceType = m.optString("sourceType", "LINK"),
                                category = m.optString("category", "Umum"),
                                playlistId = m.optString("playlistId", ""),
                                sourceUrl = m.optString("sourceUrl", ""),
                                pluginId = m.optString("pluginId", ""),
                                repositoryId = m.optString("repositoryId", ""),
                                durationMs = m.optLong("durationMs", 0L),
                                progressMs = m.optLong("progressMs", 0L),
                                lastWatchedAt = m.optLong("lastWatchedAt", 0L),
                                isFavorite = m.optBoolean("isFavorite", false),
                                createdAt = m.optLong("createdAt", System.currentTimeMillis()),
                                extraInfo = m.optString("extraInfo", ""),
                                caption = m.optString("caption", "")
                            )
                        if (!isTelegramMediaForBackup(restoredItem, existingTelegramPlaylistIds)) restoredItems.add(restoredItem)
                    }
                    val normalizedItems = restoreSourcePlaylists(database, restoredItems)
                    mediaDao.insertAll(normalizedItems)
                }

                BackupResult(
                    isSuccess = true,
                    message = if (root.optBoolean("securityCredentialsExcluded", false)) "Restore berhasil. Kredensial lokal yang sudah ada dipertahankan; profil baru perlu mengatur PIN dan mendapatkan PIN server khusus perangkat ini." else "Restore Backup Aman berhasil dipulihkan secara penuh!"
                )
                } else if (backupType == "PROFILE_BACKUP") {
                    require(currentProfileId.isNotBlank()) { "Profil penerima tidak ditemukan." }

                    // Restore personal identity only when the stable profile ID matches.
                    // A backup from another person must never rename or replace the recipient avatar.
                    val identity = root.optJSONObject("profile")
                    val sameProfileIdentity = restoreProfileIdentityMatches
                    if (sameProfileIdentity) {
                        val matchingIdentity = requireNotNull(identity)
                        val existingProfile = profileDao.getProfileById(currentProfileId)
                        if (existingProfile != null) {
                            val encodedAvatar = matchingIdentity.optString("avatarImageBase64")
                            require(isProfileAvatarBase64WithinLimit(encodedAvatar)) {
                                "Foto profil pada backup melebihi batas 8 MB."
                            }
                            val restoredAvatar = if (encodedAvatar.isNotBlank()) {
                                val decodedAvatar = Base64.decode(encodedAvatar, Base64.DEFAULT)
                                require(decodedAvatar.isNotEmpty() && decodedAvatar.size <= MAX_PROFILE_AVATAR_BYTES) {
                                    "Foto profil pada backup tidak valid atau melebihi batas 8 MB."
                                }
                                val avatarDir = File(context.filesDir, "NSiO/profile-avatars").apply { mkdirs() }
                                // Never overwrite the currently active avatar before Room commits.
                                // A unique path keeps the previous photo intact if any later restore step fails.
                                val avatarFile = File(avatarDir, "profile-$currentProfileId-${UUID.randomUUID()}.img")
                                avatarFile.writeBytes(decodedAvatar)
                                createdAvatarFile = avatarFile
                                Uri.fromFile(avatarFile).toString()
                            } else {
                                val backupAvatar = matchingIdentity.optString("avatarEmoji")
                                if (backupAvatar.isNotBlank() && !backupAvatar.startsWith("content://") && !backupAvatar.startsWith("file://")) {
                                    backupAvatar
                                } else existingProfile.avatarEmoji
                            }
                            profileDao.insertProfile(existingProfile.copy(
                                name = matchingIdentity.optString("name").takeIf { it.isNotBlank() } ?: existingProfile.name,
                                avatarEmoji = restoredAvatar
                            ))
                        }
                    }

                    val recipientSettings = profileDao.getSettings(currentProfileId)
                    val importedSettings = root.optJSONObject("settings")
                    if (sameProfileIdentity && importedSettings != null) {
                        profileDao.insertSettings(
                            ProfileSettings(
                                profileId = currentProfileId,
                                language = importedSettings.optString("language", recipientSettings?.language ?: "ID"),
                                themeMode = importedSettings.optString("themeMode", recipientSettings?.themeMode ?: "DARK"),
                                displayMode = importedSettings.optString("displayMode", recipientSettings?.displayMode ?: "TV"),
                                gridColumns = importedSettings.optInt("gridColumns", recipientSettings?.gridColumns ?: 4).coerceIn(1, 8),
                                gridColumnsPhone = importedSettings.optInt("gridColumnsPhone", recipientSettings?.gridColumnsPhone ?: 2).coerceIn(1, 8),
                                gridColumnsTv = importedSettings.optInt("gridColumnsTv", recipientSettings?.gridColumnsTv ?: 4).coerceIn(1, 8),
                                serverPin = recipientSettings?.serverPin ?: PinVault.encrypt(context, ProfileSettings(profileId = currentProfileId).serverPin)
                            )
                        )
                    }

                    val existingItems = mediaDao.getMediaListForProfile(currentProfileId)
                    val existingKeys = existingItems.associateBy(::canonicalMediaIdentity).toMutableMap()
                    val playlistDao = database.sourcePlaylistDao()
                    val existingPlaylists = playlistDao.getForProfile(currentProfileId).toMutableList()
                    val playlistIdMap = mutableMapOf<String, String>()
                    val playlistArray = root.optJSONArray("sourcePlaylists") ?: JSONArray()
                    val sourcePlaylistNames = buildMap {
                        for (index in 0 until playlistArray.length()) {
                            val playlist = playlistArray.optJSONObject(index) ?: continue
                            val id = playlist.optString("id")
                            val name = playlist.optString("name").trim()
                            if (id.isNotBlank() && name.isNotBlank()) put(id, name)
                        }
                    }
                    val backupTelegramPlaylistIds = buildSet {
                        existingPlaylists.filter(::isTelegramPlaylistForBackup).forEach { add(it.id) }
                        for (index in 0 until playlistArray.length()) {
                            val source = playlistArray.optJSONObject(index) ?: continue
                            if (isTelegramSourceReference(source.optString("sourceType"), source.optString("url"))) {
                                source.optString("id").takeIf(String::isNotBlank)?.let(::add)
                            }
                        }
                    }
                    for (i in 0 until playlistArray.length()) {
                        val source = playlistArray.optJSONObject(i) ?: continue
                        if (isTelegramSourceReference(source.optString("sourceType"), source.optString("url"))) continue
                        val sourceId = source.optString("id")
                        val name = source.optString("name").trim()
                        val url = source.optString("url").trim()
                        if (sourceId.isBlank() || name.isBlank() || url.isBlank()) continue
                        val existing = existingPlaylists.firstOrNull {
                            it.url.trim().equals(url, true) || it.id == sourceId
                        }
                        val target = existing ?: SourcePlaylist(
                            id = UUID.randomUUID().toString(),
                            profileId = currentProfileId,
                            name = name,
                            url = url,
                            sourceType = source.optString("sourceType", "LINK"),
                            itemCount = source.optInt("itemCount", 0).coerceAtLeast(0),
                            thumbnailUrl = source.optString("thumbnailUrl", "")
                        ).also {
                            playlistDao.insert(it)
                            existingPlaylists.add(it)
                        }
                        playlistIdMap[sourceId] = target.id
                    }
                    val tikTodStore = TikTodLocalStore(context)
                    val confirmedJedagPlaylistIds = if (sameProfileIdentity) {
                        sourcePlaylistNames
                            .filterValues { it.equals("JEDAG JEDUG", ignoreCase = true) }
                            .keys.mapNotNull { playlistIdMap[it] }.toSet()
                    } else emptySet()
                    if (confirmedJedagPlaylistIds.isNotEmpty()) {
                        pendingJedagJedugPlaylistIds = tikTodStore.jedagJedugPlaylistIds(currentProfileId) + confirmedJedagPlaylistIds
                    }

                    val sourceAssignments = root.optJSONObject("avatarAssignments") ?: JSONObject()
                    val importedAssignments = mutableMapOf<String, String>()
                    val confirmedAvatarAssignmentKeys = mutableSetOf<String>()
                    val mediaIdMapping = mutableMapOf<String, String>()
                    val mediaArray = root.getJSONArray("mediaItems")
                    var importedCount = 0
                    var skippedCount = 0
                    val incomingIdentities = mutableSetOf<String>()
                    for (i in 0 until mediaArray.length()) {
                        val m = mediaArray.getJSONObject(i)
                        if (isTelegramSourceReference(
                                m.optString("sourceType"), m.optString("url"),
                                m.optString("sourceUrl"), m.optString("extraInfo"),
                                m.optString("playlistId"), backupTelegramPlaylistIds
                            )) continue
                        val sourceId = m.optString("id")
                        val sourceIdentity = canonicalMediaIdentity(MediaItem(id = sourceId, profileId = currentProfileId, title = m.optString("title"), url = m.optString("url"), sourceUrl = m.optString("sourceUrl", ""), thumbnailUrl = m.optString("thumbnailUrl", "")))
                        val item = MediaItem(
                            id = UUID.randomUUID().toString(),
                            profileId = currentProfileId,
                            title = m.getString("title"),
                            url = m.getString("url"),
                            thumbnailUrl = m.optString("thumbnailUrl", ""),
                            type = m.optString("type", "VIDEO"),
                            sourceType = m.optString("sourceType", "LINK"),
                            category = m.optString("category", "Umum"),
                            playlistId = playlistIdMap[m.optString("playlistId")].orEmpty(),
                            sourceUrl = m.optString("sourceUrl", ""),
                            pluginId = m.optString("pluginId", ""),
                            repositoryId = m.optString("repositoryId", ""),
                            durationMs = m.optLong("durationMs", 0L),
                            progressMs = m.optLong("progressMs", 0L).coerceAtLeast(0L),
                            lastWatchedAt = m.optLong("lastWatchedAt", 0L).coerceAtLeast(0L),
                            isFavorite = m.optBoolean("isFavorite", false),
                            createdAt = System.currentTimeMillis(),
                            extraInfo = m.optString("extraInfo", ""),
                            caption = m.optString("caption", "")
                        )
                        val identity = canonicalMediaIdentity(item)
                        val existingMatch = existingKeys[identity] ?: if (sameProfileIdentity) {
                            // When restoring the same profile, its stable media row ID is
                            // authoritative even if the source URL changed since the backup.
                            existingItems.firstOrNull { it.id == sourceId }
                        } else null
                        val confirmedPlaylistAvatar = if (
                            m.optString("type", "VIDEO").equals("VIDEO", true) &&
                            sourcePlaylistNames[m.optString("playlistId")].equals("JJ Balqyz", ignoreCase = true)
                        ) "p2:balqyz" else null
                        // Backups may store ownership by the media row ID, Drive assignment key,
                        // or canonical URL identity. Resolve all three formats during restore.
                        val sourceAvatar = sourceAssignments.optString(sourceId).takeIf(String::isNotBlank)
                            ?: sourceAssignments.optString(TikTodFeedPolicy.assignmentKey(item)).takeIf(String::isNotBlank)
                            ?: sourceAssignments.optString(sourceIdentity).takeIf(String::isNotBlank)
                            // Legacy fallback only: explicit backup ownership always wins.
                            ?: confirmedPlaylistAvatar
                        if (!incomingIdentities.add(identity)) {
                            val duplicateMatch = existingKeys[identity]
                            duplicateMatch?.let { matched ->
                                mediaIdMapping[sourceId] = matched.id
                                if (sourceAvatar != null) {
                                    val key = TikTodFeedPolicy.assignmentKey(matched)
                                    importedAssignments[key] = sourceAvatar
                                    if (sameProfileIdentity) confirmedAvatarAssignmentKeys += key
                                }
                            }
                            skippedCount++
                            continue
                        }
                        if (existingMatch != null) {
                            // Merge policy: keep the recipient's existing media row unchanged.
                            // Only map its stable media identity so related watch/Avatar metadata
                            // can be merged without replacing the recipient's media fields.
                            mediaIdMapping[sourceId] = existingMatch.id
                            if (sourceAvatar != null) {
                                val key = TikTodFeedPolicy.assignmentKey(existingMatch)
                                importedAssignments[key] = sourceAvatar
                                if (sameProfileIdentity) confirmedAvatarAssignmentKeys += key
                            }
                            skippedCount++
                            continue
                        }
                        mediaDao.insertMedia(item)
                        existingKeys[identity] = item
                        mediaIdMapping[sourceId] = item.id
                        if (sourceAvatar != null) {
                            val key = TikTodFeedPolicy.assignmentKey(item)
                            importedAssignments[key] = sourceAvatar
                            if (sameProfileIdentity) confirmedAvatarAssignmentKeys += key
                        }
                        importedCount++
                    }

                    // Defer SharedPreferences writes until Room commits successfully.
                    pendingTikTodAssignments = importedAssignments.toMap()
                    pendingConfirmedAvatarAssignmentKeys = confirmedAvatarAssignmentKeys.toSet()
                    pendingTikTodPreferences = root.optJSONObject("tikTodPreferences")?.let { JSONObject(it.toString()) }
                    pendingTikTodEngagement = root.optJSONArray("tikTodEngagement")?.let { JSONArray(it.toString()) }
                    pendingMediaIdMapping = mediaIdMapping.toMap()
                    pendingPlaylistIdMapping = playlistIdMap.toMap()
                    if (sameProfileIdentity) {
                        pendingProfilePreferences = root.optJSONObject("profilePreferences")?.let { JSONObject(it.toString()) }
                    }
                    existingPlaylists.filterNot(::isTelegramPlaylistForBackup).forEach { playlist ->
                        playlistDao.updateCount(playlist.id, mediaDao.countForPlaylist(playlist.id))
                    }

                    BackupResult(
                        isSuccess = true,
                        message = "Restore berhasil. Ditambahkan $importedCount video/link, $skippedCount duplikat dilewati tanpa menimpa data media penerima. Data profil lain tetap dipertahankan."
                    )
                } else {
                    BackupResult(isSuccess = false, message = "Format file backup tidak dikenali.")
                }
            }
            databaseCommitted = true
            // Apply non-transactional TikTod and profile preferences only after Room commits.
            // A database rollback must never leave SharedPreferences partially restored.
            val tikTodRestoreSucceeded = runCatching {
                val tikTodStore = TikTodLocalStore(context)
                pendingJedagJedugPlaylistIds?.let { tikTodStore.setJedagJedugPlaylistIds(currentProfileId, it) }
                pendingTikTodAssignments.forEach { (mediaKey, avatarId) ->
                    tikTodStore.assignVideos(
                        currentProfileId,
                        listOf(mediaKey),
                        avatarId,
                        forceReassignment = mediaKey in pendingConfirmedAvatarAssignmentKeys
                    )
                }
                pendingTikTodPreferences?.let {
                    tikTodStore.importProfilePreferences(
                        currentProfileId, it, pendingMediaIdMapping, pendingPlaylistIdMapping,
                        restoreAvatarSelection = shouldRestoreProfileScopedSettings(
                            root.optJSONObject("profile")?.optString("id").orEmpty(), currentProfileId
                        )
                    )
                }
                pendingTikTodEngagement?.let { tikTodStore.importMediaEngagement(it, pendingMediaIdMapping) }
            }.isSuccess
            val preferenceRestoreSucceeded = pendingProfilePreferences?.let { preferences ->
                val catalogEditor = context.getSharedPreferences("nsio_catalog_preferences", Context.MODE_PRIVATE).edit()
                preferences.optString("homeFilter").takeIf(String::isNotBlank)?.let {
                    catalogEditor.putString("home_filter_$currentProfileId", it)
                }
                preferences.optString("homeSort").takeIf(String::isNotBlank)?.let {
                    catalogEditor.putString("home_sort_$currentProfileId", it)
                }
                val catalogSaved = catalogEditor.commit()
                val pluginOrderSaved = preferences.optJSONArray("cloudStreamPluginOrder")?.let { order ->
                    context.getSharedPreferences("nsio_cloudstream_plugin_order", Context.MODE_PRIVATE).edit()
                        .putString("plugin_order_$currentProfileId", order.toString())
                        .commit()
                } ?: true
                catalogSaved && pluginOrderSaved
            } ?: true
            val committedResult = if (result.isSuccess && (!preferenceRestoreSucceeded || !tikTodRestoreSucceeded)) {
                result.copy(message = result.message + " Sebagian pengaturan TikTod/profil belum berhasil disimpan.")
            } else result
            // Legacy profile backups may contain Telegram credentials, but restoring a profile
            // must never replace the application-global Telegram login/session.
            val telegramResult = committedResult
            val finalResult = if (backupType == "PROFILE_BACKUP" && telegramResult.isSuccess && restoreProfileIdentityMatches) {
                val pluginBackup = root.optJSONObject("cloudStreamBackup")
                if (pluginBackup != null) {
                    runCatching { PluginManager.getInstance(context).restoreBackupData(pluginBackup) }
                        .fold(
                            onSuccess = { (restored, failed) ->
                                telegramResult.copy(message = telegramResult.message + " Plugin CloudStream dipulihkan: $restored; gagal dipasang ulang: $failed.")
                            },
                            onFailure = { error ->
                                telegramResult.copy(message = telegramResult.message + " Metadata/plugin CloudStream belum seluruhnya dipulihkan: ${error.localizedMessage}.")
                            }
                        )
                } else telegramResult
            } else telegramResult
            return@withContext finalResult
        } catch (e: Exception) {
            if (!databaseCommitted) createdAvatarFile?.let { runCatching { it.delete() } }
            BackupResult(isSuccess = false, message = "Gagal memulihkan backup: ${e.localizedMessage}")
        }
    }

    /**
     * Reuses an existing source playlist by profile + URL so a locally edited
     * title survives restore. Media IDs are remapped to the retained playlist ID.
     */
    private suspend fun restoreSourcePlaylists(database: AppDatabase, media: List<MediaItem>): List<MediaItem> {
        val playlistDao = database.sourcePlaylistDao()
        val normalized = media.toMutableList()
        media.filter { it.sourceUrl.isNotBlank() }
            .groupBy { it.profileId to it.sourceUrl }
            .forEach { (_, items) ->
                val first = items.first()
                val existing = playlistDao.findByUrl(first.profileId, first.sourceUrl)
                val playlistId = existing?.id ?: first.playlistId.ifBlank { first.sourceUrl }
                val playlist = existing?.copy(
                    itemCount = items.size,
                    updatedAt = System.currentTimeMillis()
                ) ?: SourcePlaylist(
                    id = playlistId,
                    profileId = first.profileId,
                    name = first.sourceUrl.substringAfter("//").substringBefore("/").ifBlank { first.title },
                    url = first.sourceUrl,
                    sourceType = first.sourceType,
                    itemCount = items.size
                )
                playlistDao.insert(playlist)
                val itemIds = items.mapTo(hashSetOf()) { it.id }
                normalized.indices.forEach { index ->
                    val item = normalized[index]
                    if (item.id in itemIds) normalized[index] = item.copy(playlistId = playlistId)
                }
            }
        return normalized
    }
}
