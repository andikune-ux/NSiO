package com.example.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.example.data.backup.BackupResult
import com.example.data.backup.BackupAmanManager
import com.example.data.backup.BackupUtils
import com.example.data.download.VideoDownloadManager
import com.example.data.extractor.LinkExtractor
import com.example.data.extractor.ParseResult
import com.example.data.firebase.AuthState
import com.example.data.firebase.CloudMediaRepository
import com.example.data.firebase.FirebaseAuthManager
import com.example.data.firebase.FirebaseStorageRepository
import com.example.data.local.AppDatabase
import com.example.data.security.PinVault
import com.example.data.security.TelegramPinStore
import com.example.data.security.TelegramApiCredentialStore
import com.example.tiktok.TikTodLocalStore
import com.example.data.model.MediaItem
import com.example.data.model.MediaRefreshPolicy
import com.example.data.model.MediaSourceClassifier
import com.example.data.model.Profile
import com.example.data.model.ProfileSettings
import com.example.data.model.SourcePlaylist
import com.example.data.model.TelegramSourceLinkPolicy
import com.example.data.telegram.TelegramClientManager
import com.example.data.telegram.TelegramAccountReset
import com.example.data.telegram.TelegramCatalogSync
import com.example.data.telegram.telegramPlaybackMimeType
import com.example.data.telegram.telegramPlaybackUrl
import com.example.data.telegram.resolveTelegramPlaybackFormat
import kotlin.coroutines.resume
import com.example.data.plugin.PluginManager
import com.example.data.plugin.CloudStreamStream
import com.example.embedded.modules.ddtv.server.DdtvStream
import com.example.player.PlayerRuntime
import com.example.player.normalizePlaybackUrl
import com.example.player.shouldUseNativePlayer
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.UUID
import java.io.File

data class CloudStreamHealthEvent(
    val timestamp: Long,
    val succeeded: Boolean,
    val responseTimeMs: Long,
    val message: String? = null
)

data class CloudStreamSourceHealth(
    val lastSuccessAt: Long = 0L,
    val lastError: String? = null,
    val hasNext: Boolean? = null,
    val consecutiveFailures: Int = 0,
    val lastAttemptAt: Long = 0L,
    val nextAutoRetryAt: Long = 0L,
    val lastResponseTimeMs: Long = 0L,
    val history: List<CloudStreamHealthEvent> = emptyList()
)

data class CloudStreamDetailState(
    val requestId: Long = 0L,
    val loading: Boolean = false,
    val entry: com.example.data.plugin.CloudStreamPluginEntry? = null,
    val content: com.example.data.plugin.CloudStreamContent? = null,
    val error: String? = null
)

data class CloudStreamPlayerCatalog(
    val entry: com.example.data.plugin.CloudStreamPluginEntry,
    val content: com.example.data.plugin.CloudStreamContent
)

data class TikTodBackgroundSession(
    val profileId: String,
    val category: Int,
    val avatarId: String,
    val telegramPlaylistId: String?,
    val mediaId: String,
    val positionMs: Long,
    val wasPlaying: Boolean
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val database = AppDatabase.getInstance(application)
    private val mediaDao = database.mediaDao()
    private val profileDao = database.profileDao()
    private val sourcePlaylistDao = database.sourcePlaylistDao()

    val pluginManager = PluginManager.getInstance(application)
    val downloadManager = VideoDownloadManager.getInstance(application)
    val downloads = downloadManager.downloads
    val player = PlayerRuntime.get(application)
    private val homeGridPositions = mutableMapOf<String, Pair<Int, Int>>()

    // Home catalog presentation must survive while PlayerScreen temporarily replaces HomeScreen.
    private val _homeExpandedCatalogKey = MutableStateFlow<String?>(null)
    val homeExpandedCatalogKey: StateFlow<String?> = _homeExpandedCatalogKey.asStateFlow()

    private val _homeExpandedSourceType = MutableStateFlow<String?>(null)
    val homeExpandedSourceType: StateFlow<String?> = _homeExpandedSourceType.asStateFlow()

    private val _homeSelectedVideoFilters = MutableStateFlow<Set<String>>(emptySet())
    val homeSelectedVideoFilters: StateFlow<Set<String>> = _homeSelectedVideoFilters.asStateFlow()

    fun setHomeExpandedCatalogKey(value: String?) {
        _homeExpandedCatalogKey.value = value
    }

    fun setHomeExpandedSourceType(value: String?) {
        _homeExpandedSourceType.value = value
    }

    fun setHomeSelectedVideoFilters(value: Set<String>) {
        _homeSelectedVideoFilters.value = value
    }
    private var ddtvCatalogScrollOffset = 0

    fun homeGridScrollPosition(key: String): Pair<Int, Int> =
        homeGridPositions[key] ?: (0 to 0)

    fun saveHomeGridScrollPosition(key: String, index: Int, offset: Int) {
        if (key.isBlank()) return
        homeGridPositions[key] = index.coerceAtLeast(0) to offset.coerceAtLeast(0)
    }

    fun ddtvCatalogScrollPosition(): Int = ddtvCatalogScrollOffset

    fun saveDdtvCatalogScrollPosition(offset: Int) {
        ddtvCatalogScrollOffset = offset.coerceAtLeast(0)
    }

    private var cloudStreamVerifierJob: Job? = null
    private class TelegramMetadataRecoveryRequest(resumePlayback: Boolean) {
        val resumePlayback = java.util.concurrent.atomic.AtomicBoolean(resumePlayback)
        val promoteToPlayback = kotlinx.coroutines.CompletableDeferred<Unit>().apply {
            if (resumePlayback) complete(Unit)
        }
        fun promote() {
            resumePlayback.set(true)
            promoteToPlayback.complete(Unit)
        }
    }
    private val telegramMetadataRecoveryInFlight =
        java.util.concurrent.ConcurrentHashMap<String, TelegramMetadataRecoveryRequest>()
    private val telegramNewMessageSyncJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    // TDLib can emit several updates for one chat in quick succession. Keep a pending
    // marker instead of cancelling an active catalog sync, otherwise its page checkpoint
    // may never be acknowledged and the newest post can be missed until another refresh.
    private val telegramNewMessageSyncPending = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val telegramNewMediaListener: (Long) -> Unit = { chatId -> scheduleTelegramNewMediaSync(chatId) }
    // Keep poster lookups away from the playback lane so scrolling cannot starve a video tap.
    private val telegramMetadataBackgroundSlots = Semaphore(2)
    private val telegramPlaybackMetadataSlots = Semaphore(1)

    init {
        TelegramClientManager.onNewMediaMessage = telegramNewMediaListener
        // Reset the previous account store before any TDLib client can reopen it.
        // Resume an already-configured account only after that migration is complete.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val resetReady = runCatching { TelegramAccountReset.resetLegacyAccountOnce(application) }.getOrDefault(false)
            if (resetReady) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    _isTelegramUnlocked.value = !TelegramPinStore.isEnabled(application)
                }
                val credentials = runCatching { TelegramApiCredentialStore(application).loadOrThrow() }.getOrNull()
                if (credentials != null) TelegramClientManager.initialize(application, "app-global")
            }
        }

        // Only CloudStream items may enter the plugin URL refresh path.
        player.isCloudStreamSourceActive = {
            _currentlyPlaying.value?.sourceType.equals("CLOUDSTREAM", ignoreCase = true)
        }

        // Expired CDN URLs are re-resolved through the original provider, not retried
        // from the stale in-memory stream list.
        player.onCloudStreamRefreshRequested = { resumePositionMs ->
            val item = _currentlyPlaying.value
            if (item == null || item.sourceType != "CLOUDSTREAM" || item.pluginId.isBlank()) {
                false
            } else {
                runCatching {
                    val metadata = org.json.JSONObject(item.extraInfo)
                    val providerName = metadata.optString("providerName").takeIf { it.isNotBlank() }
                        ?: return@runCatching false
                    val playbackData = metadata.optString("playbackData").takeIf { it.isNotBlank() }
                        ?: return@runCatching false
                    val entry = pluginManager.findCloudStreamPlugin(item.pluginId) ?: return@runCatching false
                    val freshStreams = pluginManager.loadCloudStreamLinks(entry, providerName, playbackData)
                        .filter { it.url.isNotBlank() }
                        .distinctBy { it.url to it.referer }
                    val fresh = freshStreams.maxByOrNull { it.quality } ?: return@runCatching false
                    val headers = fresh.headers.toMutableMap().apply {
                        if (fresh.referer.isNotBlank() && keys.none { it.equals("Referer", true) }) {
                            put("Referer", fresh.referer)
                        }
                    }
                    val type = fresh.streamType.substringAfterLast('.').uppercase()
                    val extension = runCatching {
                        java.net.URI(fresh.url).path.substringAfterLast('.', "").uppercase()
                    }.getOrDefault("")
                    val mimeType = when {
                        type.contains("M3U8") || type.contains("HLS") || extension == "M3U8" -> "application/x-mpegURL"
                        type.contains("DASH") || type == "MPD" || extension == "MPD" -> "application/dash+xml"
                        type.contains("WEBM") || extension == "WEBM" -> "video/webm"
                        type.contains("MKV") || type.contains("MATROSKA") || extension == "MKV" -> "video/x-matroska"
                        type.contains("MP4") || type.contains("VIDEO") || extension == "MP4" -> "video/mp4"
                        else -> null
                    }
                    player.playWithMimeType(
                        url = fresh.url,
                        title = item.title,
                        startPositionMs = resumePositionMs,
                        requestHeaders = headers,
                        mimeType = mimeType,
                        externalSubtitles = fresh.subtitles,
                        videoInterceptor = fresh.videoInterceptor,
                        pluginStreams = freshStreams,
                        mediaCacheKey = item.sourceType + ":" + item.id
                    )
                    true
                }.getOrDefault(false)
            }
        }
    }

    /**
     * A live TDLib media update refreshes only the matching saved playlists.
     * Bursts are coalesced per chat. An active refresh is never cancelled: another update
     * arriving during the scan schedules one follow-up pass after the current checkpoint
     * has been safely acknowledged.
     */
    private fun scheduleTelegramNewMediaSync(chatId: Long) {
        if (chatId == 0L) return
        synchronized(telegramNewMessageSyncJobs) {
            telegramNewMessageSyncPending.add(chatId)
            if (telegramNewMessageSyncJobs[chatId]?.isActive == true) return

            lateinit var job: Job
            job = viewModelScope.launch(
                kotlinx.coroutines.Dispatchers.IO,
                start = kotlinx.coroutines.CoroutineStart.LAZY
            ) {
                try {
                    do {
                        // One checkpointed pass catches every message received before it starts.
                        telegramNewMessageSyncPending.remove(chatId)
                        delay(900L)
                        for (profile in profileDao.getAllProfilesList()) {
                            val matches = sourcePlaylistDao.getForProfile(profile.id).filter { playlist ->
                                playlist.sourceType.startsWith("TELEGRAM", true) &&
                                    playlist.url.trim().removePrefix("telegram://chat/")
                                        .substringBefore('/').substringBefore('?').toLongOrNull() == chatId
                            }
                            for (playlist in matches) {
                                if (!isActive) return@launch
                                runCatching {
                                    TelegramCatalogSync.run(getApplication<Application>(), database, profile.id, playlist.id)
                                }.onFailure { error ->
                                    Log.w("NSiO.TelegramSync", "Live refresh failed for chat=$chatId playlist=${playlist.id}", error)
                                }
                            }
                        }
                        // If TDLib reported more posts while this pass was running, do one
                        // more incremental pass. The pending flag coalesces update bursts.
                    } while (isActive && telegramNewMessageSyncPending.contains(chatId))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("NSiO.TelegramSync", "Live Telegram refresh failed for chat=$chatId", error)
                } finally {
                    synchronized(telegramNewMessageSyncJobs) {
                        telegramNewMessageSyncJobs.remove(chatId, job)
                        // Close the small race where an update arrives after the loop's
                        // final pending check but before this job is removed from the map.
                        if (telegramNewMessageSyncPending.contains(chatId)) {
                            scheduleTelegramNewMediaSync(chatId)
                        }
                    }
                }
            }
            telegramNewMessageSyncJobs[chatId] = job
            job.start()
        }
    }

    /**
     * Older builds stored Telegram media under filesDir, which Android's
     * Clear cache action cannot remove. Reconcile DB references and reclaim
     * only managed legacy media when the app starts; account/database data
     * and explicit user downloads are outside these directories.
     */
    private fun scheduleLegacyTelegramStorageCleanup(context: Application) {
        val legacyDirectories = listOf(
            File(context.filesDir, "telegram/tdlib/files"),
            File(context.filesDir, "telegram/imported"),
            File(context.filesDir, "telegram/thumbnails"),
            File(context.filesDir, "telegram/profiles")
        )
        if (legacyDirectories.none { it.exists() && !it.list().isNullOrEmpty() }) return

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // Let the initial UI/player construction finish before acquiring the
            // cache maintenance lease. Active playback/downloads are never interrupted.
            kotlinx.coroutines.delay(1_500L)
            val cleaned = runCatching {
                com.example.data.cache.AppCacheCleaner.clear(context)
            }.onFailure {
                Log.w("NSiO.TelegramStorage", "Pembersihan penyimpanan Telegram lama gagal.", it)
            }.getOrDefault(false)

            if (cleaned) {
                Log.i("NSiO.TelegramStorage", "Cache Telegram lama di filesDir berhasil dibersihkan.")
            } else {
                Log.w("NSiO.TelegramStorage", "Pembersihan cache Telegram lama belum tuntas; file yang masih direferensikan atau sedang digunakan dipertahankan.")
            }
        }
    }

    // Firebase Auth & Cloud Firestore Integration
    val authManager = FirebaseAuthManager(application)
    val authState: StateFlow<AuthState> = authManager.authState
    val cloudRepository = CloudMediaRepository(application)
    private val storageRepository = FirebaseStorageRepository()

    private val _isCloudSyncing = MutableStateFlow(false)
    val isCloudSyncing: StateFlow<Boolean> = _isCloudSyncing.asStateFlow()
    private val _isImportingLocalFile = MutableStateFlow(false)
    val isImportingLocalFile: StateFlow<Boolean> = _isImportingLocalFile.asStateFlow()

    // Profiles state
    private val _profiles = MutableStateFlow<List<Profile>>(emptyList())
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()

    private val _activeProfile = MutableStateFlow<Profile?>(null)
    val activeProfile: StateFlow<Profile?> = _activeProfile.asStateFlow()

    private val _settings = MutableStateFlow(ProfileSettings(profileId = "default"))
    val settings: StateFlow<ProfileSettings> = _settings.asStateFlow()

    private val devModePreferences = application.getSharedPreferences("nsio_developer_preferences", Application.MODE_PRIVATE)
    // Keep Home catalog selection independently for each local profile.
    private val catalogPreferences = application.getSharedPreferences("nsio_catalog_preferences", Application.MODE_PRIVATE)
    private val cloudStreamHealthPreferences = application.getSharedPreferences("nsio_cloudstream_health", Application.MODE_PRIVATE)
    private val cloudStreamOrderPreferences = application.getSharedPreferences("nsio_cloudstream_plugin_order", Application.MODE_PRIVATE)
    private val _devMode = MutableStateFlow(devModePreferences.getBoolean("dev_mode_enabled", false))
    val devMode: StateFlow<Boolean> = _devMode.asStateFlow()

    fun setDevModeEnabled(enabled: Boolean) {
        devModePreferences.edit().putBoolean("dev_mode_enabled", enabled).apply()
        _devMode.value = enabled
        showStatus(if (enabled) "Mode Dev aktif. Teks layar dapat diseleksi dan disalin." else "Mode Dev nonaktif.")
    }

    // Content state
    private val _mediaList = MutableStateFlow<List<MediaItem>>(emptyList())
    val mediaList: StateFlow<List<MediaItem>> = _mediaList.asStateFlow()

    private val _sourcePlaylists = MutableStateFlow<List<SourcePlaylist>>(emptyList())
    val sourcePlaylists: StateFlow<List<SourcePlaylist>> = _sourcePlaylists.asStateFlow()

    private val _isTelegramUnlocked = MutableStateFlow(!TelegramPinStore.isEnabled(application))
    val isTelegramUnlocked: StateFlow<Boolean> = _isTelegramUnlocked.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow("ALL") // "ALL", "LINK", "FILE", "SERVER"
    val selectedFilter: StateFlow<String> = _selectedFilter.asStateFlow()

    private val _selectedSort = MutableStateFlow("RECENT")
    val selectedSort: StateFlow<String> = _selectedSort.asStateFlow()

    // Currently playing media
    private val _playbackPreparationMessage = MutableStateFlow<String?>(null)
    val playbackPreparationMessage: StateFlow<String?> = _playbackPreparationMessage.asStateFlow()
    private val _telegramPlaybackPreparationFailed = MutableStateFlow(false)
    val telegramPlaybackPreparationFailed: StateFlow<Boolean> = _telegramPlaybackPreparationFailed.asStateFlow()
    private val _telegramPlaybackPreparationError = MutableStateFlow<String?>(null)
    val telegramPlaybackPreparationError: StateFlow<String?> = _telegramPlaybackPreparationError.asStateFlow()

    private fun failTelegramPlaybackPreparation(itemId: String, message: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
            // A late callback from video A must never replace the state of video B.
            if (_currentlyPlaying.value?.id != itemId) return@launch
            _playbackPreparationMessage.value = null
            _telegramPlaybackPreparationFailed.value = true
            _telegramPlaybackPreparationError.value = message
            showStatus(message)
        }
    }

    /**
     * Opens the player shell immediately while a CloudStream provider resolves a real stream URL.
     * The temporary item is replaced by the stable history item once a playable URL is available.
     */
    fun beginCloudStreamPlaybackPreparation(
        contentUrl: String,
        title: String,
        posterUrl: String?,
        category: String = "CloudStream • Film"
    ) {
        player.clearError()
        player.stop()
        _playbackPreparationMessage.value = "Menghubungkan ke sumber video..."
        _currentlyPlaying.value = MediaItem(
            id = "cloudstream-preparing:${UUID.randomUUID()}",
            profileId = _activeProfile.value?.id ?: "cloudstream-preparing",
            title = title.ifBlank { "CloudStream" },
            url = contentUrl,
            thumbnailUrl = posterUrl.orEmpty(),
            type = "VIDEO",
            sourceType = "CLOUDSTREAM",
            category = category
        )
    }

    fun cancelCloudStreamPlaybackPreparation(message: String) {
        if (_currentlyPlaying.value?.id?.startsWith("cloudstream-preparing:") == true) {
            _currentlyPlaying.value = null
        }
        _playbackPreparationMessage.value = null
        showStatus(message)
    }
    private val _currentlyPlaying = MutableStateFlow<MediaItem?>(null)
    val currentlyPlaying: StateFlow<MediaItem?> = _currentlyPlaying.asStateFlow()

    // CloudStream detail loading is owned by the ViewModel so navigating between
    // screens never cancels it or reports "The coroutine scope left the composition".
    private val _cloudStreamDetailState = MutableStateFlow(CloudStreamDetailState())
    val cloudStreamDetailState: StateFlow<CloudStreamDetailState> = _cloudStreamDetailState.asStateFlow()
    private val _cloudStreamDetailRequestId = MutableStateFlow(0L)
    val cloudStreamDetailRequestId: StateFlow<Long> = _cloudStreamDetailRequestId.asStateFlow()
    private var cloudStreamDetailJob: Job? = null
    private var cloudStreamDetailRetryAction: (() -> Unit)? = null

    private val _cloudStreamPlayerCatalog = MutableStateFlow<CloudStreamPlayerCatalog?>(null)
    val cloudStreamPlayerCatalog: StateFlow<CloudStreamPlayerCatalog?> = _cloudStreamPlayerCatalog.asStateFlow()

    fun setCloudStreamPlayerCatalog(
        entry: com.example.data.plugin.CloudStreamPluginEntry?,
        content: com.example.data.plugin.CloudStreamContent?
    ) {
        _cloudStreamPlayerCatalog.value = if (entry != null && content != null && content.episodes.isNotEmpty()) {
            CloudStreamPlayerCatalog(entry, content)
        } else null
    }

    fun playCloudStreamCatalogEpisode(episode: com.example.data.plugin.CloudStreamEpisodeItem) {
        val catalog = _cloudStreamPlayerCatalog.value ?: return
        val content = catalog.content
        if (episode !in content.episodes || episode.data.isBlank()) {
            showStatus("Data episode tidak tersedia.")
            return
        }
        val label = listOfNotNull(
            episode.season?.let { "S$it" },
            episode.episode?.let { "E$it" },
            episode.name.takeIf { it.isNotBlank() }
        ).joinToString(" • ").ifBlank { "Episode" }
        val poster = episode.posterUrl?.takeIf { it.isNotBlank() } ?: content.posterUrl
        val metadata = content.externalIds + buildMap {
            episode.season?.let { put("season", it.toString()) }
            episode.episode?.let { put("episode", it.toString()) }
        }
        beginCloudStreamPlaybackPreparation(content.url, label, poster, "CloudStream • Episode")
        viewModelScope.launch {
            runCatching {
                val streams = pluginManager.loadCloudStreamLinks(catalog.entry, content.providerName, episode.data)
                    .filter { it.url.isNotBlank() }
                val stream = streams.maxByOrNull { it.quality }
                    ?: throw IllegalStateException("Provider tidak menemukan sumber episode yang dapat diputar.")
                val headers = stream.headers.toMutableMap().apply {
                    if (stream.referer.isNotBlank() && keys.none { it.equals("Referer", true) }) put("Referer", stream.referer)
                }
                val streamType = stream.streamType.substringAfterLast('.').uppercase()
                val extension = runCatching { java.net.URI(stream.url).path.substringAfterLast('.', "").uppercase() }.getOrDefault("")
                val mimeType = when {
                    streamType in setOf("M3U8", "HLS") || extension == "M3U8" -> "application/x-mpegURL"
                    streamType in setOf("DASH", "MPD") || extension == "MPD" -> "application/dash+xml"
                    streamType == "MP4" || extension == "MP4" -> "video/mp4"
                    streamType == "WEBM" || extension == "WEBM" -> "video/webm"
                    streamType in setOf("MKV", "MATROSKA") || extension == "MKV" -> "video/x-matroska"
                    else -> null
                }
                playCloudStreamEpisode(
                    entry = catalog.entry,
                    contentUrl = content.url,
                    providerName = content.providerName,
                    playbackData = episode.data,
                    title = label,
                    posterUrl = poster,
                    durationMs = (episode.runtimeSeconds?.toLong() ?: 0L) * 1_000L,
                    streamUrl = stream.url,
                    requestHeaders = headers,
                    mimeType = mimeType,
                    externalSubtitles = stream.subtitles,
                    extractorData = stream.extractorData,
                    videoInterceptor = stream.videoInterceptor,
                    availablePluginStreams = streams,
                    skipMetadata = metadata
                )
            }.onFailure { error ->
                cancelCloudStreamPlaybackPreparation("Gagal memutar episode: ${error.localizedMessage ?: "sumber tidak tersedia"}")
            }
        }
    }

    /** Runs work that must survive a composable leaving the composition. */
    fun launchPersistent(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit): Job =
        viewModelScope.launch(block = block)

    private fun cloudStreamProviderName(item: MediaItem): String {
        val metadata = runCatching { org.json.JSONObject(item.extraInfo) }.getOrNull()
        return metadata?.optString("providerName")?.takeIf { it.isNotBlank() }
            ?: item.extraInfo
    }

    private fun startCloudStreamDetailLoad(
        retry: () -> Unit,
        loader: suspend () -> Pair<
            com.example.data.plugin.CloudStreamPluginEntry,
            com.example.data.plugin.CloudStreamContent
            >
    ) {
        val requestId = _cloudStreamDetailRequestId.value + 1L
        _cloudStreamDetailRequestId.value = requestId
        cloudStreamDetailJob?.cancel()
        cloudStreamDetailRetryAction = retry
        _cloudStreamDetailState.value = CloudStreamDetailState(requestId = requestId, loading = true)
        cloudStreamDetailJob = viewModelScope.launch {
            val result = runCatching { loader() }
            val failure = result.exceptionOrNull()
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            if (requestId != _cloudStreamDetailRequestId.value) return@launch
            result.onSuccess { (entry, content) ->
                _cloudStreamDetailState.value = CloudStreamDetailState(
                    requestId = requestId,
                    loading = false,
                    entry = entry,
                    content = content
                )
            }.onFailure { error ->
                _cloudStreamDetailState.value = CloudStreamDetailState(
                    requestId = requestId,
                    loading = false,
                    error = "Gagal membuka detail CloudStream: " +
                        (error.localizedMessage ?: "provider tidak merespons")
                )
            }
        }
    }

    fun requestCloudStreamDetail(item: MediaItem) {
        if (!item.sourceType.equals("CLOUDSTREAM", ignoreCase = true)) {
            Log.w("NSiO.CloudStreamDetail", "Rejected detail request: item=" + item.id + ", source=" + item.sourceType)
            showStatus("Item ini bukan konten CloudStream.")
            return
        }
        Log.i("NSiO.CloudStreamDetail", "Poster tapped: item=" + item.id + ", plugin=" + item.pluginId + ", provider=" + item.extraInfo + ", url=" + item.url)
        startCloudStreamDetailLoad(
            retry = { requestCloudStreamDetail(item) },
            loader = {
                val entry = pluginManager.findCloudStreamPlugin(item.pluginId)
                    ?: throw IllegalStateException(
                        "Plugin asal konten tidak ditemukan/terpasang. ID tersimpan: '" +
                            item.pluginId + "'."
                    )
                val content = pluginManager.loadCloudStreamContent(
                    entry,
                    cloudStreamProviderName(item),
                    item.url
                )
                entry to content.copy(
                    posterUrl = content.posterUrl?.takeIf { it.isNotBlank() } ?: item.thumbnailUrl,
                    title = content.title.ifBlank { item.title }
                )
            }
        )
    }

    fun openCloudStreamDetail(
        entry: com.example.data.plugin.CloudStreamPluginEntry,
        providerName: String,
        contentUrl: String,
        fallbackPoster: String? = null,
        fallbackYear: Int? = null,
        fallbackTitle: String? = null
    ) {
        startCloudStreamDetailLoad(
            retry = {
                openCloudStreamDetail(
                    entry, providerName, contentUrl, fallbackPoster, fallbackYear, fallbackTitle
                )
            },
            loader = {
                val loaded = pluginManager.loadCloudStreamContent(entry, providerName, contentUrl)
                entry to loaded.copy(
                    posterUrl = loaded.posterUrl?.takeIf { it.isNotBlank() } ?: fallbackPoster,
                    year = loaded.year ?: fallbackYear,
                    title = loaded.title.ifBlank { fallbackTitle.orEmpty() }
                )
            }
        )
    }

    fun openCloudStreamDetailByExternalId(
        entry: com.example.data.plugin.CloudStreamPluginEntry,
        syncIdName: String,
        id: String
    ) {
        startCloudStreamDetailLoad(
            retry = { openCloudStreamDetailByExternalId(entry, syncIdName, id) },
            loader = {
                val matches = pluginManager.resolveCloudStreamExternalId(entry, syncIdName, id)
                val match = matches.firstOrNull()
                    ?: throw IllegalStateException(
                        "Tidak ada provider plugin yang mendukung ID $syncIdName."
                    )
                entry to pluginManager.loadCloudStreamContent(
                    entry, match.providerName, match.contentUrl
                )
            }
        )
    }

    fun retryCloudStreamDetail() {
        cloudStreamDetailRetryAction?.invoke()
    }

    fun dismissCloudStreamDetail() {
        _cloudStreamDetailRequestId.value = _cloudStreamDetailRequestId.value + 1L
        cloudStreamDetailJob?.cancel()
        cloudStreamDetailJob = null
        cloudStreamDetailRetryAction = null
        _cloudStreamDetailState.value = CloudStreamDetailState(
            requestId = _cloudStreamDetailRequestId.value
        )
    }

    // Toast / Feedback message
    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    // Set when device-bound encrypted PIN data cannot be recovered and must be reset locally.
    private var didRecoverLocalPin = false

    // Keep only one database observer per active profile.
    private var mediaObserverJob: Job? = null
    private var playbackPersistenceJob: Job? = null
    private var playlistObserverJob: Job? = null
    private var sourceRefreshJob: Job? = null
    private val _refreshingDrivePlaylistIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingDrivePlaylistIds: StateFlow<Set<String>> = _refreshingDrivePlaylistIds.asStateFlow()
    private val _isRefreshingAllDriveSources = MutableStateFlow(false)
    val isRefreshingAllDriveSources: StateFlow<Boolean> = _isRefreshingAllDriveSources.asStateFlow()
    private var telegramSyncJob: Job? = null
    private val pendingTelegramPlaylistIds = linkedSetOf<String>()
    private var pendingAllTelegramRefresh = false
    private val _refreshingTelegramPlaylistIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingTelegramPlaylistIds: StateFlow<Set<String>> = _refreshingTelegramPlaylistIds.asStateFlow()
    private val _isRefreshingAllTelegramSources = MutableStateFlow(false)
    val isRefreshingAllTelegramSources: StateFlow<Boolean> = _isRefreshingAllTelegramSources.asStateFlow()
    private var cloudStreamHomeRefreshJob: Job? = null
    private var cloudStreamHomeLoadMoreJob: Job? = null
    private var pluginCatalogRefreshJob: Job? = null
    private val cloudStreamHomePages = mutableMapOf<String, Int>()
    private val cloudStreamHomeHasNext = mutableMapOf<String, Boolean>()
    // Pagination state is tracked per plugin, provider, and declared main-page request.
    private val cloudStreamHomeSectionPages = mutableMapOf<String, Int>()
    private val cloudStreamHomeSectionHasNext = mutableMapOf<String, Boolean>()

    private fun cloudStreamSectionStateKey(
        pluginId: String,
        section: com.example.data.plugin.CloudStreamHomeSection
    ): String = "$pluginId|${section.providerName}|${section.requestName}"

    private fun cloudStreamSectionPageRequests(pluginId: String): Map<String, Int> {
        val prefix = "$pluginId|"
        return cloudStreamHomeSectionPages.keys
            .filter { it.startsWith(prefix) }
            .associate { stateKey ->
                val requestKey = stateKey.removePrefix(prefix)
                val currentPage = cloudStreamHomeSectionPages[stateKey] ?: 1
                requestKey to if (cloudStreamHomeSectionHasNext[stateKey] == true) currentPage + 1 else 0
            }
    }

    private fun updateCloudStreamSectionPagination(
        pluginId: String,
        sections: List<com.example.data.plugin.CloudStreamHomeSection>,
        requestedPages: Map<String, Int>? = null,
        reset: Boolean = false
    ) {
        val prefix = "$pluginId|"
        if (reset) {
            cloudStreamHomeSectionPages.keys.filter { it.startsWith(prefix) }.forEach { cloudStreamHomeSectionPages.remove(it) }
            cloudStreamHomeSectionHasNext.keys.filter { it.startsWith(prefix) }.forEach { cloudStreamHomeSectionHasNext.remove(it) }
        }
        sections.forEach { section ->
            val key = cloudStreamSectionStateKey(pluginId, section)
            val requestKey = "${section.providerName}|${section.requestName}"
            val page = requestedPages?.get(requestKey) ?: 1
            if (page > 0) cloudStreamHomeSectionPages[key] = page
            cloudStreamHomeSectionHasNext[key] = section.hasNext
        }
        val hasNext = cloudStreamHomeSectionHasNext
            .filterKeys { it.startsWith(prefix) }
            .values.any { it }
        cloudStreamHomeHasNext[pluginId] = hasNext
        cloudStreamHomePages[pluginId] = cloudStreamHomeSectionPages
            .filterKeys { it.startsWith(prefix) }
            .values.maxOrNull() ?: 1
    }
    private val cloudStreamAutoRetryJobs = mutableMapOf<String, Job>()
    private val _isLoadingMoreCloudStreamHome = MutableStateFlow(false)
    val isLoadingMoreCloudStreamHome: StateFlow<Boolean> = _isLoadingMoreCloudStreamHome.asStateFlow()
    private val _cloudStreamSourceHealth = MutableStateFlow<Map<String, CloudStreamSourceHealth>>(emptyMap())
    val cloudStreamSourceHealth: StateFlow<Map<String, CloudStreamSourceHealth>> = _cloudStreamSourceHealth.asStateFlow()
    private val _cloudStreamPluginOrder = MutableStateFlow<List<String>>(emptyList())
    val cloudStreamPluginOrder: StateFlow<List<String>> = _cloudStreamPluginOrder.asStateFlow()
    private val _refreshingCloudStreamPluginId = MutableStateFlow<String?>(null)
    val refreshingCloudStreamPluginId: StateFlow<String?> = _refreshingCloudStreamPluginId.asStateFlow()

    private fun cloudStreamOrderKey(profileId: String) = "plugin_order_$profileId"

    private fun loadCloudStreamPluginOrder(profileId: String): List<String> {
        val raw = cloudStreamOrderPreferences.getString(cloudStreamOrderKey(profileId), null) ?: return emptyList()
        return runCatching {
            val json = org.json.JSONArray(raw)
            (0 until json.length()).mapNotNull { index -> json.optString(index).takeIf { it.isNotBlank() } }.distinct()
        }.getOrDefault(emptyList())
    }

    private fun prioritizeCloudStreamEntries(entries: List<com.example.data.plugin.CloudStreamPluginEntry>): List<com.example.data.plugin.CloudStreamPluginEntry> {
        val order = _cloudStreamPluginOrder.value.withIndex().associate { it.value to it.index }
        return entries.sortedWith(compareBy<com.example.data.plugin.CloudStreamPluginEntry> { entry ->
            order[pluginManager.cloudStreamPluginId(entry)] ?: Int.MAX_VALUE
        }.thenBy { it.name.lowercase() })
    }

    fun moveCloudStreamPluginOrder(pluginId: String, direction: Int, visiblePluginIds: List<String>) {
        val profileId = _activeProfile.value?.id ?: return
        if (direction == 0 || pluginId !in visiblePluginIds) return
        val savedOrder = _cloudStreamPluginOrder.value
        val current = (savedOrder.filter { it in visiblePluginIds } +
            visiblePluginIds.filter { it !in savedOrder } +
            savedOrder.filter { it !in visiblePluginIds }).distinct().toMutableList()
        val from = current.indexOf(pluginId)
        val to = (from + direction.coerceIn(-1, 1)).coerceIn(0, visiblePluginIds.size - 1)
        if (from == to) return
        val targetId = visiblePluginIds.getOrNull(to) ?: return
        val targetIndex = current.indexOf(targetId)
        if (targetIndex < 0) return
        val moved = current.removeAt(from)
        current.add(targetIndex.coerceIn(0, current.size), moved)
        _cloudStreamPluginOrder.value = current
        val json = org.json.JSONArray().apply { current.forEach { put(it) } }
        cloudStreamOrderPreferences.edit().putString(cloudStreamOrderKey(profileId), json.toString()).apply()
    }

    private fun loadCloudStreamSourceHealth(profileId: String): Map<String, CloudStreamSourceHealth> {
        val prefix = "$profileId|"
        return cloudStreamHealthPreferences.all.entries
            .filter { it.key.startsWith(prefix) && it.value is String }
            .mapNotNull { (key, raw) ->
                runCatching {
                    val pluginId = key.removePrefix(prefix)
                    val values = org.json.JSONObject(raw as String)
                    pluginId to CloudStreamSourceHealth(
                        lastSuccessAt = values.optLong("lastSuccessAt", 0L),
                        lastError = values.optString("lastError").takeIf { it.isNotBlank() && it != "null" },
                        hasNext = if (values.has("hasNext") && !values.isNull("hasNext")) values.optBoolean("hasNext") else null,
                        consecutiveFailures = values.optInt("consecutiveFailures", 0).coerceAtLeast(0),
                        lastAttemptAt = values.optLong("lastAttemptAt", 0L),
                        nextAutoRetryAt = values.optLong("nextAutoRetryAt", 0L),
                        lastResponseTimeMs = values.optLong("lastResponseTimeMs", 0L).coerceAtLeast(0L),
                        history = runCatching {
                            val events = values.optJSONArray("history") ?: org.json.JSONArray()
                            (0 until events.length()).mapNotNull { index ->
                                val event = events.optJSONObject(index) ?: return@mapNotNull null
                                CloudStreamHealthEvent(
                                    timestamp = event.optLong("timestamp", 0L),
                                    succeeded = event.optBoolean("succeeded", false),
                                    responseTimeMs = event.optLong("responseTimeMs", 0L).coerceAtLeast(0L),
                                    message = event.optString("message").takeIf { it.isNotBlank() && it != "null" }
                                )
                            }.takeLast(10)
                        }.getOrDefault(emptyList())
                    )
                }.getOrNull()
            }.toMap()
    }

    private fun updateCloudStreamSourceHealth(
        profileId: String,
        pluginId: String,
        hasNext: Boolean? = null,
        error: String? = null,
        succeeded: Boolean = false,
        responseTimeMs: Long? = null
    ) {
        if (_activeProfile.value?.id != profileId) return
        val previous = _cloudStreamSourceHealth.value[pluginId] ?: CloudStreamSourceHealth()
        val now = System.currentTimeMillis()
        val failureCount = if (succeeded) 0 else previous.consecutiveFailures + 1
        val retryDelay = if (succeeded || failureCount < 2) 0L else
            (60_000L * (1L shl (failureCount - 2).coerceIn(0, 5))).coerceAtMost(30 * 60_000L)
        val event = CloudStreamHealthEvent(
            timestamp = now,
            succeeded = succeeded,
            responseTimeMs = responseTimeMs?.coerceAtLeast(0L) ?: 0L,
            message = if (succeeded) "Berhasil" else (error ?: previous.lastError ?: "Gagal memuat sumber")
        )
        val updated = previous.copy(
            history = (previous.history + event).takeLast(10),
            lastSuccessAt = if (succeeded) now else previous.lastSuccessAt,
            lastError = if (succeeded) null else error ?: previous.lastError,
            hasNext = hasNext ?: previous.hasNext,
            consecutiveFailures = failureCount,
            lastAttemptAt = now,
            nextAutoRetryAt = if (succeeded) 0L else if (retryDelay > 0L) now + retryDelay else 0L,
            lastResponseTimeMs = responseTimeMs?.coerceAtLeast(0L) ?: previous.lastResponseTimeMs
        )
        _cloudStreamSourceHealth.value = _cloudStreamSourceHealth.value + (pluginId to updated)
        val values = org.json.JSONObject()
            .put("lastSuccessAt", updated.lastSuccessAt)
            .put("lastError", updated.lastError ?: org.json.JSONObject.NULL)
            .put("hasNext", updated.hasNext ?: org.json.JSONObject.NULL)
            .put("consecutiveFailures", updated.consecutiveFailures)
            .put("lastAttemptAt", updated.lastAttemptAt)
            .put("nextAutoRetryAt", updated.nextAutoRetryAt)
            .put("lastResponseTimeMs", updated.lastResponseTimeMs)
            .put("history", org.json.JSONArray().apply {
                updated.history.forEach { event ->
                    put(org.json.JSONObject()
                        .put("timestamp", event.timestamp)
                        .put("succeeded", event.succeeded)
                        .put("responseTimeMs", event.responseTimeMs)
                        .put("message", event.message ?: org.json.JSONObject.NULL))
                }
            })
        cloudStreamHealthPreferences.edit()
            .putString("$profileId|$pluginId", values.toString())
            .apply()
        val retryKey = "$profileId|$pluginId"
        if (succeeded) {
            cloudStreamAutoRetryJobs.remove(retryKey)?.cancel()
        } else if (updated.consecutiveFailures >= 2) {
            scheduleCloudStreamAutoRetry(profileId, pluginId, updated.nextAutoRetryAt)
        }
    }


    /**
     * Retry a repeatedly failing source with exponential backoff.
     * Retries are profile-scoped and never run concurrently for the same provider.
     */
    private fun scheduleCloudStreamAutoRetry(profileId: String, pluginId: String, retryAt: Long) {
        val retryKey = "$profileId|$pluginId"
        if (_selectedFilter.value != "CLOUDSTREAM_PLUGIN:$pluginId") return
        if (retryAt <= 0L || cloudStreamAutoRetryJobs[retryKey]?.isActive == true) return
        cloudStreamAutoRetryJobs[retryKey] = viewModelScope.launch {
            try {
                val waitMs = (retryAt - System.currentTimeMillis()).coerceAtLeast(0L)
                if (waitMs > 0L) kotlinx.coroutines.delay(waitMs)
                while (_activeProfile.value?.id == profileId &&
                    (cloudStreamHomeRefreshJob?.isActive == true ||
                        cloudStreamHomeLoadMoreJob?.isActive == true ||
                        _refreshingCloudStreamPluginId.value != null)) {
                    kotlinx.coroutines.delay(30_000L)
                }
                if (_activeProfile.value?.id != profileId || _selectedFilter.value != "CLOUDSTREAM_PLUGIN:$pluginId") return@launch
                val health = _cloudStreamSourceHealth.value[pluginId] ?: return@launch
                if (health.consecutiveFailures < 2 || health.nextAutoRetryAt > System.currentTimeMillis()) return@launch
                refreshCloudStreamPluginOnHome(pluginId)
            } finally {
                cloudStreamAutoRetryJobs.remove(retryKey)
            }
        }
    }

    private val _playbackQueue = MutableStateFlow<List<MediaItem>>(emptyList())
    val playbackQueue: StateFlow<List<MediaItem>> = _playbackQueue.asStateFlow()
    private var playbackQueueBase: List<MediaItem> = emptyList()
    private var playbackQueueOrder: List<MediaItem> = emptyList()
    private var playbackQueueIndex: Int = -1
    private var handledPlaybackEnd = false
    @Volatile private var tikTodModeActive = false

    @Volatile private var tikTodBackgroundSession: TikTodBackgroundSession? = null

    @Synchronized
    fun saveTikTodBackgroundSession(session: TikTodBackgroundSession) {
        tikTodBackgroundSession = session
    }

    @Synchronized
    fun getTikTodBackgroundSession(profileId: String?): TikTodBackgroundSession? {
        if (profileId.isNullOrBlank()) return null
        return tikTodBackgroundSession?.takeIf { it.profileId == profileId }
    }

    @Synchronized
    fun clearTikTodBackgroundSession(mediaId: String? = null) {
        val saved = tikTodBackgroundSession ?: return
        if (mediaId == null || saved.mediaId == mediaId) {
            tikTodBackgroundSession = null
        }
    }

    /** TikTod owns feed advancement and must not inherit the regular player's Repeat mode. */
    fun setTikTodModeActive(active: Boolean) {
        tikTodModeActive = active
    }

    private fun syncPlaybackQueue(current: MediaItem, forceRebuild: Boolean = false) {
        val drivePlaylistIds = _sourcePlaylists.value
            .filter { it.sourceType.equals("DRIVE", ignoreCase = true) }
            .mapTo(mutableSetOf()) { it.id }
        val base = com.example.player.PlaybackQueuePolicy
            .filterForCurrentSource(_mediaList.value, current, drivePlaylistIds)
        // Compare complete media values so refreshed titles/thumbnails are reflected
        // even when an item's stable ID has not changed.
        val baseChanged = base != playbackQueueBase
        if (forceRebuild || playbackQueueOrder.none { it.id == current.id }) {
            playbackQueueBase = base
            playbackQueueOrder = com.example.player.PlaybackQueuePolicy.build(
                base, current.id, player.playerState.value.shuffleEnabled
            )
        } else if (baseChanged) {
            playbackQueueOrder = com.example.player.PlaybackQueuePolicy.reconcile(
                base,
                current.id,
                player.playerState.value.shuffleEnabled,
                playbackQueueOrder
            )
            playbackQueueBase = base
        }
        playbackQueueIndex = playbackQueueOrder.indexOfFirst { it.id == current.id }
        _playbackQueue.value = playbackQueueOrder
    }

    fun togglePlaybackShuffle() {
        player.toggleShuffle()
        val current = _currentlyPlaying.value ?: return
        syncPlaybackQueue(current, forceRebuild = true)
    }

    fun canSkipPlayback(direction: Int): Boolean {
        val current = _currentlyPlaying.value ?: return false
        syncPlaybackQueue(current)
        return com.example.player.PlaybackQueuePolicy.adjacentIndex(
            playbackQueueOrder.size,
            playbackQueueIndex,
            direction,
            player.playerState.value.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ALL
        ) != null
    }

    fun skipPlayback(direction: Int): Boolean {
        val current = _currentlyPlaying.value ?: return false
        syncPlaybackQueue(current)
        val targetIndex = com.example.player.PlaybackQueuePolicy.adjacentIndex(
            playbackQueueOrder.size,
            playbackQueueIndex,
            direction,
            player.playerState.value.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ALL
        ) ?: return false
        val target = playbackQueueOrder.getOrNull(targetIndex) ?: return false
        playMedia(target)
        return true
    }

    private fun handlePlaybackEnded() {
        val current = _currentlyPlaying.value ?: return
        when (player.playerState.value.repeatMode) {
            androidx.media3.common.Player.REPEAT_MODE_ONE -> playMedia(current)
            else -> skipPlayback(1)
        }
    }

    init {
        loadInitialData()
        observeAuthForCloudSync()
        viewModelScope.launch {
            player.playerState.collect { state ->
                if (state.playbackEnded && !handledPlaybackEnd) {
                    handledPlaybackEnd = true
                    if (!tikTodModeActive) handlePlaybackEnded()
                } else if (!state.playbackEnded) {
                    handledPlaybackEnd = false
                }
            }
        }
    }

    private fun observeAuthForCloudSync() {
        viewModelScope.launch {
            authState.collect { state ->
                if (state is AuthState.Authenticated) {
                    val user = state.user
                    try {
                        cloudRepository.saveUserProfile(
                            userId = user.uid,
                            email = user.email,
                            displayName = user.displayName,
                            photoUrl = user.photoUrl?.toString()
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun loadInitialData() {
        viewModelScope.launch {
            val existingProfiles = profileDao.getAllProfilesList()
            if (existingProfiles.isEmpty()) {
                val defaultProfile = Profile(
                    id = "profile_utama",
                    name = "Utama",
                    avatarEmoji = "👑",
                    isPinEnabled = false,
                    isDefault = true
                )
                profileDao.insertProfile(defaultProfile)
                val defaultSettings = ProfileSettings(profileId = defaultProfile.id)
                profileDao.insertSettings(defaultSettings.copy(serverPin = PinVault.encrypt(getApplication(), defaultSettings.serverPin)))

                // Keep every profile inactive until the user explicitly selects one
                // on the post-calculator profile chooser.
                _profiles.value = listOf(defaultProfile)
                _activeProfile.value = null
                _mediaList.value = emptyList()
                _sourcePlaylists.value = emptyList()
            } else {
                val decodedProfiles = existingProfiles.map { stored ->
                    val wasEncrypted = PinVault.isEncrypted(stored.pin)
                    val pin = PinVault.decrypt(getApplication(), stored.pin)
                    val lostProtectedPin = stored.isPinEnabled && wasEncrypted && pin.isBlank()
                    when {
                        lostProtectedPin -> {
                            // A device-bound Keystore key cannot be restored from backup.
                            // Disable only the unrecoverable local PIN instead of locking the profile.
                            profileDao.updateProfile(stored.copy(pin = "", isPinEnabled = false))
                            didRecoverLocalPin = true
                        }
                        stored.pin.isNotBlank() && !wasEncrypted -> {
                            profileDao.updateProfile(stored.copy(pin = PinVault.encrypt(getApplication(), pin)))
                        }
                    }
                    stored.copy(pin = if (lostProtectedPin) "" else pin, isPinEnabled = if (lostProtectedPin) false else stored.isPinEnabled)
                }
                // Do not auto-select the default or last-used profile. No account data
                // becomes active until the user chooses a profile from ProfileLoginScreen.
                _profiles.value = decodedProfiles
                _activeProfile.value = null
                _mediaList.value = emptyList()
                _sourcePlaylists.value = emptyList()
                _settings.value = ProfileSettings(profileId = "")
            }

            if (didRecoverLocalPin) {
                showStatus("Kunci keamanan perangkat berubah. PIN lokal yang tidak dapat dipulihkan telah direset; silakan atur PIN baru di Pengaturan.")
            }

            observeActiveProfileMedia()
            observeSourcePlaylists()
            viewModelScope.launch {
                kotlinx.coroutines.delay(1_000)
                refreshAllSourcePlaylists()
            }
        }
    }

    private fun observeActiveProfileMedia() {
        val current = _activeProfile.value ?: return
        mediaObserverJob?.cancel()
        _mediaList.value = emptyList()
        mediaObserverJob = viewModelScope.launch {
            // Observe table invalidations, but fetch the catalog in bounded pages so
            // large profiles never require one unbounded Room CursorWindow read.
            database.invalidationTracker.createFlow("media_items")
                .map { mediaDao.getMediaForProfileBatched(current.id) }
                .flowOn(kotlinx.coroutines.Dispatchers.IO)
                .collect { list ->
                    // Ignore late emissions from a profile that is no longer active.
                    if (_activeProfile.value?.id == current.id) {
                        _mediaList.value = list
                        _currentlyPlaying.value?.let { syncPlaybackQueue(it) }
                    }
                }
        }
    }

    private fun observeSourcePlaylists() {
        val current = _activeProfile.value ?: return
        playlistObserverJob?.cancel()
        _sourcePlaylists.value = emptyList()
        playlistObserverJob = viewModelScope.launch {
            sourcePlaylistDao.observeForProfile(current.id).collect { playlists ->
                if (_activeProfile.value?.id == current.id) {
                    _sourcePlaylists.value = playlists
                    _currentlyPlaying.value?.let { syncPlaybackQueue(it) }
                }
            }
        }
    }

    fun switchProfile(profile: Profile, enteredPin: String? = null) {
        if (profile.isPinEnabled && enteredPin != profile.pin) {
            showStatus("Verifikasi PIN wajib dilakukan sebelum beralih ke profil '${profile.name}'.")
            return
        }
        if (profile.isPinEnabled && !profile.pin.matches(Regex("\\d{4}|\\d{6}"))) {
            showStatus("PIN profil tidak valid. Akses ditolak.")
            return
        }
        viewModelScope.launch {
            if (_activeProfile.value?.id == profile.id) return@launch
            _activeProfile.value = profile
            TelegramClientManager.selectProfile(getApplication(), profile.id)
            if (_currentlyPlaying.value?.sourceType?.startsWith("TELEGRAM", true) == true) {
                player.stop()
                _currentlyPlaying.value = null
                _playbackPreparationMessage.value = null
            }
            _isTelegramUnlocked.value = !TelegramPinStore.isEnabled(getApplication())
            _settings.value = loadSettingsForProfile(profile.id)
            _cloudStreamSourceHealth.value = loadCloudStreamSourceHealth(profile.id)
            _cloudStreamPluginOrder.value = loadCloudStreamPluginOrder(profile.id)
            cloudStreamAutoRetryJobs.values.forEach { it.cancel() }
            cloudStreamAutoRetryJobs.clear()
            _cloudStreamSourceHealth.value.forEach { (pluginId, health) ->
                if (health.consecutiveFailures >= 2) scheduleCloudStreamAutoRetry(profile.id, pluginId, health.nextAutoRetryAt)
            }
            _selectedFilter.value = loadSelectedFilter(profile.id)
            _selectedSort.value = loadSelectedSort(profile.id)
            observeActiveProfileMedia()
            observeSourcePlaylists()
            showStatus("Beralih ke profil '${profile.name}'")
        }
    }

    fun addProfile(
        name: String,
        avatar: String,
        pin: String,
        isPinEnabled: Boolean,
        switchToNewProfile: Boolean = true
    ) {
        if (name.isBlank() || (isPinEnabled && !pin.matches(Regex("\\d{4}|\\d{6}")))) {
            showStatus(if (name.isBlank()) "Nama profil wajib diisi" else "PIN profil harus tepat 4 atau 6 digit")
            return
        }
        viewModelScope.launch {
            val newProfile = Profile(
                id = UUID.randomUUID().toString(),
                name = name,
                avatarEmoji = avatar.ifEmpty { "👤" },
                pin = pin,
                isPinEnabled = isPinEnabled,
                isDefault = false
            )
            profileDao.insertProfile(newProfile.copy(pin = PinVault.encrypt(getApplication(), newProfile.pin)))
            val newSettings = ProfileSettings(profileId = newProfile.id)
            profileDao.insertSettings(newSettings.copy(serverPin = PinVault.encrypt(getApplication(), newSettings.serverPin)))
            _profiles.value = profileDao.getAllProfilesList().map { it.copy(pin = PinVault.decrypt(getApplication(), it.pin)) }
            if (switchToNewProfile) switchProfile(newProfile, enteredPin = newProfile.pin)
        }
    }

    fun updateProfileDetails(profile: Profile, newName: String, avatarImage: String) {
        val cleanName = newName.trim()
        if (cleanName.isBlank()) {
            showStatus("Nama profil tidak boleh kosong")
            return
        }
        viewModelScope.launch {
            val latest = profileDao.getProfileById(profile.id) ?: run {
                showStatus("Profil tidak ditemukan")
                return@launch
            }
            val updated = latest.copy(name = cleanName, avatarEmoji = avatarImage)
            profileDao.updateProfile(updated)
            _profiles.value = profileDao.getAllProfilesList().map {
                it.copy(pin = PinVault.decrypt(getApplication(), it.pin))
            }
            if (_activeProfile.value?.id == updated.id) {
                _activeProfile.value = updated.copy(pin = PinVault.decrypt(getApplication(), updated.pin))
            }
            showStatus("Profil '${cleanName}' berhasil diperbarui")
        }
    }
    fun updateProfilePin(profile: Profile, newPin: String) {
        if (!newPin.matches(Regex("\\d{4}|\\d{6}"))) {
            showStatus("PIN harus tepat 4 atau 6 digit angka")
            return
        }
        viewModelScope.launch {
            val latest = profileDao.getProfileById(profile.id) ?: run {
                showStatus("Profil tidak ditemukan")
                return@launch
            }
            val updated = latest.copy(pin = PinVault.encrypt(getApplication(), newPin), isPinEnabled = true)
            profileDao.updateProfile(updated)
            val decodedUpdated = updated.copy(pin = newPin)
            _profiles.value = profileDao.getAllProfilesList().map { it.copy(pin = PinVault.decrypt(getApplication(), it.pin)) }
            if (_activeProfile.value?.id == decodedUpdated.id) _activeProfile.value = decodedUpdated
            showStatus("PIN profil berhasil diperbarui")
        }
    }

    fun disableProfilePin(profile: Profile, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            runCatching {
                val latest = profileDao.getProfileById(profile.id)
                    ?: throw IllegalStateException("Profil tidak ditemukan")
                val changedRows = profileDao.disableProfilePin(latest.id)
                check(changedRows == 1) { "Perubahan PIN tidak tersimpan di database." }
                val persisted = profileDao.getProfileById(latest.id)
                    ?: throw IllegalStateException("Profil tidak ditemukan setelah perubahan.")
                check(!persisted.isPinEnabled && persisted.pin.isBlank()) {
                    "Database masih menyimpan perlindungan PIN profil."
                }
                val refreshedProfiles = profileDao.getAllProfilesList().map { stored ->
                    stored.copy(pin = PinVault.decrypt(getApplication(), stored.pin))
                }
                _profiles.value = refreshedProfiles
                if (_activeProfile.value?.id == persisted.id) {
                    _activeProfile.value = persisted.copy(pin = "")
                }
                showStatus("PIN profil '${persisted.name}' berhasil dinonaktifkan")
            }.onFailure { error ->
                showStatus("Gagal menonaktifkan PIN: ${error.localizedMessage ?: "kesalahan penyimpanan"}")
            }
            val success = profileDao.getProfileById(profile.id)?.let {
                !it.isPinEnabled && it.pin.isBlank()
            } == true
            onResult(success)
        }
    }

    private suspend fun loadSettingsForProfile(profileId: String): ProfileSettings {
        val stored = profileDao.getSettings(profileId) ?: ProfileSettings(profileId = profileId)
        val wasEncrypted = PinVault.isEncrypted(stored.serverPin)
        val plainPin = PinVault.decrypt(getApplication(), stored.serverPin)
        if (stored.serverPin.isNotBlank() && wasEncrypted && plainPin.isBlank()) {
            // The previous Keystore key is gone: generate a fresh device-local server PIN.
            val replacementPin = ProfileSettings(profileId = profileId).serverPin
            profileDao.insertSettings(stored.copy(serverPin = PinVault.encrypt(getApplication(), replacementPin)))
            didRecoverLocalPin = true
            return stored.copy(serverPin = replacementPin)
        }
        val effectivePin = plainPin.ifBlank { "123456" }
        if (stored.serverPin.isBlank() || !wasEncrypted) {
            profileDao.insertSettings(stored.copy(serverPin = PinVault.encrypt(getApplication(), effectivePin)))
        }
        return stored.copy(serverPin = effectivePin)
    }

    fun updateSettings(newSettings: ProfileSettings) {
        viewModelScope.launch {
            profileDao.insertSettings(newSettings.copy(serverPin = PinVault.encrypt(getApplication(), newSettings.serverPin)))
            _settings.value = newSettings
            showStatus("Pengaturan berhasil disimpan")
        }
    }

    fun toggleDisplayMode() {
        val nextMode = when (_settings.value.displayMode) {
            "TV" -> "HP"
            "HP" -> "AUTO"
            else -> "TV"
        }
        val updated = _settings.value.copy(displayMode = nextMode)
        updateSettings(updated)
        showStatus("Mode Tampilan: $nextMode")
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    private fun filterPreferenceKey(profileId: String) = "home_filter_$profileId"

    private fun loadSelectedFilter(profileId: String): String {
        val saved = catalogPreferences.getString(filterPreferenceKey(profileId), "ALL") ?: "ALL"
        // Migrate the removed Server filter so older profiles do not open on an empty catalog.
        return if (saved == "SERVER") "ALL" else saved
    }

    private fun sortPreferenceKey(profileId: String) = "home_sort_$profileId"

    private fun loadSelectedSort(profileId: String): String =
        catalogPreferences.getString(sortPreferenceKey(profileId), "RECENT") ?: "RECENT"

    fun selectSort(sort: String) {
        val supported = setOf("RECENT", "TITLE", "CONTINUE", "HISTORY", "FAVORITES")
        if (sort !in supported) return
        _selectedSort.value = sort
        _activeProfile.value?.id?.let { profileId ->
            catalogPreferences.edit().putString(sortPreferenceKey(profileId), sort).apply()
        }
    }

    fun selectFilter(filter: String) {
        _selectedFilter.value = filter
        _activeProfile.value?.id?.let { profileId ->
            catalogPreferences.edit().putString(filterPreferenceKey(profileId), filter).apply()
        }
    }

    fun unlockTelegramAccess() {
        _isTelegramUnlocked.value = true
    }

    fun lockTelegramAccess() {
        // Never leave Telegram locked when no valid PIN has been configured.
        _isTelegramUnlocked.value = !TelegramPinStore.isEnabled(getApplication())
    }

    // --- Firebase Auth & Cloud Firestore Operations ---
    fun signInWithGoogle() {
        viewModelScope.launch {
            showStatus("Menghubungkan ke Google...")
            val result = authManager.signInWithGoogle()
            result.onSuccess { user ->
                showStatus("Selamat datang, ${user.displayName ?: user.email ?: "Pengguna"}")
                // Auto sync
                syncToCloud()
            }.onFailure { e ->
                showStatus("Gagal login: ${e.localizedMessage ?: "Coba lagi"}")
            }
        }
    }

    fun signOut() {
        authManager.signOut()
        showStatus("Berhasil keluar dari akun")
    }

    fun syncToCloud() {
        val user = authManager.currentUser ?: run {
            showStatus("Silakan login Google terlebih dahulu untuk sinkronisasi cloud")
            return
        }
        viewModelScope.launch {
            _isCloudSyncing.value = true
            try {
                cloudRepository.saveUserProfile(
                    userId = user.uid,
                    email = user.email,
                    displayName = user.displayName,
                    photoUrl = user.photoUrl?.toString()
                )
                val allProfiles = profileDao.getAllProfilesList()
                val allSettings = profileDao.getAllSettingsList()
                cloudRepository.syncProfileMetadata(user.uid, allProfiles, allSettings)
                var totalSynced = 0
                allProfiles.forEach { profile ->
                    val localPlaylists = sourcePlaylistDao.getForProfile(profile.id)
                    cloudRepository.syncSourcePlaylists(user.uid, profile.id, localPlaylists)
                    val localItems = mediaDao.getMediaListForProfile(profile.id)
                    totalSynced += cloudRepository.syncLocalListToCloud(user.uid, profile.id, localItems)
                }
                showStatus("$totalSynced item dan metadata ${allProfiles.size} profil berhasil disinkronkan ke Cloud Firestore!")
            } catch (e: Exception) {
                showStatus("Gagal sinkronisasi: ${e.localizedMessage ?: "periksa koneksi"}")
            } finally {
                _isCloudSyncing.value = false
            }
        }
    }

    fun restoreFromCloud() {
        val user = authManager.currentUser ?: run {
            showStatus("Silakan login Google terlebih dahulu untuk memulihkan dari cloud")
            return
        }
        viewModelScope.launch {
            _isCloudSyncing.value = true
            try {
                // Restore portable profile metadata first so media never points
                // to profiles that do not exist on this device.
                val (cloudProfiles, cloudSettings) = cloudRepository.fetchProfileMetadata(user.uid)
                val cloudItems = cloudRepository.fetchMediaItems(user.uid)
                val cloudPlaylists = cloudRepository.fetchSourcePlaylists(user.uid)
                val profileIdsInCloud = cloudProfiles.mapTo(mutableSetOf()) { it.id }
                val legacyProfileIds = (
                    cloudItems.map { it.profileId } +
                        cloudPlaylists.map { it.profileId } +
                        cloudSettings.map { it.profileId }
                    ).distinct()
                val legacyProfiles = legacyProfileIds
                    .filter { it !in profileIdsInCloud }
                    .map { profileId ->
                        Profile(
                            id = profileId,
                            name = if (profileId == "profile_utama") "Utama" else "Profil dipulihkan",
                            isDefault = profileId == "profile_utama",
                            isPinEnabled = false
                        )
                    }
                val profilesToRestore = (cloudProfiles + legacyProfiles).distinctBy { it.id }
                val restoredItems = if (cloudItems.isEmpty() && profilesToRestore.isEmpty() && cloudPlaylists.isEmpty()) {
                    emptyList()
                } else {
                    database.withTransaction {
                        // Preserve the device's current default profile. A cloud
                        // restore must never introduce a second default profile.
                        var hasDefaultProfile = profileDao.getAllProfilesList().any { it.isDefault }
                        profilesToRestore.forEach { cloudProfile ->
                            if (profileDao.getProfileById(cloudProfile.id) == null) {
                                val makeDefault = cloudProfile.isDefault && !hasDefaultProfile
                                profileDao.insertProfile(
                                    cloudProfile.copy(
                                        pin = "",
                                        isPinEnabled = false,
                                        isDefault = makeDefault
                                    )
                                )
                                if (makeDefault) hasDefaultProfile = true
                            }
                        }
                        cloudSettings.forEach { cloudSetting ->
                            val localSettings = profileDao.getSettings(cloudSetting.profileId)
                            // Keep the encrypted device-local server PIN; cloud only carries preferences.
                            val serverPin = localSettings?.serverPin
                                ?: PinVault.encrypt(getApplication(), cloudSetting.serverPin)
                            profileDao.insertSettings(cloudSetting.copy(serverPin = serverPin))
                        }
                        cloudPlaylists.forEach { cloudPlaylist ->
                            val existing = sourcePlaylistDao.findByUrl(cloudPlaylist.profileId, cloudPlaylist.url)
                            if (existing == null) {
                                sourcePlaylistDao.insert(cloudPlaylist)
                            } else {
                                // Keep the local user-edited title; only reconcile metadata.
                                sourcePlaylistDao.insert(
                                    existing.copy(
                                        itemCount = cloudPlaylist.itemCount,
                                        updatedAt = maxOf(existing.updatedAt, cloudPlaylist.updatedAt)
                                    )
                                )
                            }
                        }
                        val normalized = restoreSourcePlaylistsForItems(cloudItems)
                        if (normalized.isNotEmpty()) mediaDao.insertAll(normalized)
                        normalized
                    }
                }

                if (cloudItems.isEmpty() && profilesToRestore.isEmpty() && cloudPlaylists.isEmpty()) {
                    showStatus("Belum ada data profil atau media di Cloud")
                } else {
                    _profiles.value = profileDao.getAllProfilesList().map { stored ->
                        stored.copy(pin = PinVault.decrypt(getApplication(), stored.pin))
                    }
                    _activeProfile.value?.let { active ->
                        _settings.value = loadSettingsForProfile(active.id)
                    }
                    showStatus(
                        "${profilesToRestore.size} profil, ${cloudPlaylists.size} playlist, dan ${restoredItems.size} item berhasil dipulihkan. " +
                            "PIN profil dan PIN server tetap aman dan tidak dipindahkan antarperangkat."
                    )
                }
            } catch (e: Exception) {
                showStatus("Gagal memulihkan: ${e.localizedMessage ?: "periksa koneksi dan coba lagi"}")
            } finally {
                _isCloudSyncing.value = false
            }
        }
    }

    private suspend fun restoreSourcePlaylistsForItems(items: List<MediaItem>): List<MediaItem> {
        val normalized = items.toMutableList()
        items.filter { it.sourceUrl.isNotBlank() }
            .groupBy { Triple(it.profileId, it.playlistId.ifBlank { it.sourceUrl }, it.sourceUrl) }
            .values.forEach { group ->
                val first = group.first()
                val existing = sourcePlaylistDao.findByUrl(first.profileId, first.sourceUrl)
                val playlistId = existing?.id ?: first.playlistId.ifBlank { UUID.randomUUID().toString() }
                val playlist = existing ?: SourcePlaylist(
                    id = playlistId,
                    profileId = first.profileId,
                    name = first.sourceUrl.substringAfter("//").substringBefore("/").ifBlank { first.title },
                    url = first.sourceUrl,
                    sourceType = first.sourceType,
                    itemCount = group.size,
                    createdAt = group.minOfOrNull { it.createdAt } ?: System.currentTimeMillis()
                )
                sourcePlaylistDao.insert(playlist.copy(itemCount = group.size, updatedAt = System.currentTimeMillis()))
                val ids = group.mapTo(hashSetOf()) { it.id }
                normalized.indices.forEach { index ->
                    val item = normalized[index]
                    if (item.id in ids) normalized[index] = item.copy(playlistId = playlistId)
                }
            }
        return normalized
    }

    /** Resolve a Telegram public link to its chat ID, then create and populate its playlist. */
    fun addTelegramSource(url: String, sourceName: String = "", onFinished: (String) -> Unit) {
        val profileId = _activeProfile.value?.id ?: run { onFinished("Error: profil aktif tidak ditemukan."); return }
        if (TelegramClientManager.state.value.stage != TelegramClientManager.AuthStage.READY) {
            onFinished("Hubungkan akun Telegram terlebih dahulu.")
            return
        }
        viewModelScope.launch {
            val message = runCatching {
                val (chatId, detail) = kotlinx.coroutines.suspendCancellableCoroutine<Pair<Long?, String>> { continuation ->
                    TelegramClientManager.resolveSourceLink(url) { resolvedId, resultMessage ->
                        if (continuation.isActive) continuation.resume(resolvedId to resultMessage)
                    }
                }
                val resolvedChatId = chatId ?: throw IllegalArgumentException(detail)
                val chatTitle = TelegramClientManager.state.value.chats.firstOrNull { it.id == resolvedChatId }?.title
                    ?.takeIf { it.isNotBlank() }
                    ?: sourceName.trim().take(48).ifBlank { "Telegram $resolvedChatId" }
                addTelegramChatPlaylist(resolvedChatId, chatTitle)
                "Sumber Telegram '$chatTitle' berhasil ditambahkan. Pengambilan media sedang dimulai."
            }.getOrElse { "Error: ${it.localizedMessage ?: "tautan Telegram tidak dapat diakses"}" }
            onFinished(message)
        }
    }

    /** Register a selected Telegram chat and report completion only after local persistence. */
    fun addTelegramChatPlaylist(
        chatId: Long,
        chatTitle: String,
        onFinished: (Boolean) -> Unit = {}
    ) {
        val profileId = _activeProfile.value?.id ?: run {
            showStatus("Profil aktif tidak ditemukan")
            onFinished(false)
            return
        }
        viewModelScope.launch {
            val success = runCatching {
                var playlist = ensureSourcePlaylist("telegram://chat/$chatId", chatTitle, "TELEGRAM", profileId)
                val photoPath = kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                    TelegramClientManager.downloadChatPhoto(chatId) { path ->
                        if (continuation.isActive) continuation.resume(path)
                    }
                }
                if (!photoPath.isNullOrBlank()) {
                    val sourceFile = File(photoPath)
                    if (sourceFile.isFile && sourceFile.length() > 0L) {
                        val extension = sourceFile.extension.takeIf { it.isNotBlank() } ?: "jpg"
                        val targetDir = File(getApplication<Application>().filesDir, "telegram/profiles").apply { mkdirs() }
                        val targetFile = File(targetDir, "$chatId.$extension")
                        sourceFile.copyTo(targetFile, overwrite = true)
                        TelegramClientManager.state.value.chats.firstOrNull { it.id == chatId }
                            ?.photoFileId?.let(TelegramClientManager::deleteDownloadedFile)
                        playlist = playlist.copy(thumbnailUrl = Uri.fromFile(targetFile).toString(), updatedAt = System.currentTimeMillis())
                        sourcePlaylistDao.update(playlist)
                    }
                }
                authManager.currentUser?.let { user ->
                    runCatching { cloudRepository.syncSourcePlaylists(user.uid, profileId, listOf(playlist)) }
                }
                showStatus("Sumber Telegram '${playlist.name}' tersimpan. Mengambil media yang dapat diakses…")
                startTelegramPlaylistRefresh(playlist.id, announceResult = true)
                true
            }.onFailure {
                showStatus("Gagal menambahkan sumber Telegram: ${it.localizedMessage ?: "kesalahan database"}")
            }.getOrDefault(false)
            onFinished(success)
        }
    }

    /** Add selected Telegram sources sequentially and report actual save results. */
    fun addTelegramChatPlaylistsBatch(
        chats: List<Pair<Long, String>>,
        onFinished: (added: Int, failed: Int) -> Unit = { _, _ -> }
    ) {
        viewModelScope.launch {
            var added = 0
            var failed = 0
            chats.distinctBy { it.first }.forEach { (chatId, title) ->
                val success = kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { continuation ->
                    addTelegramChatPlaylist(chatId, title) { result ->
                        if (continuation.isActive) continuation.resume(result)
                    }
                }
                if (success) added++ else failed++
            }
            onFinished(added, failed)
        }
    }
    /**
     * Synchronizes every saved Telegram group/channel playlist from the oldest accessible
     * history to the newest post. Existing IDs are retained, so repeat syncs only add new media.
     */
    fun syncTelegramPlaylists() {
        startTelegramPlaylistRefresh(onlyPlaylistId = null, announceResult = false)
    }

    fun refreshTelegramPlaylist(playlistId: String) {
        startTelegramPlaylistRefresh(onlyPlaylistId = playlistId, announceResult = true)
    }

    fun refreshAllTelegramPlaylists() {
        startTelegramPlaylistRefresh(onlyPlaylistId = null, announceResult = true)
    }

    private fun startTelegramPlaylistRefresh(onlyPlaylistId: String?, announceResult: Boolean) {
        val profileId = _activeProfile.value?.id
        val telegramState = TelegramClientManager.state.value
        if (profileId == null) {
            if (announceResult) showStatus("Profil aktif belum siap. Coba lagi setelah NSiO selesai memuat profil.")
            return
        }
        if (telegramState.stage != TelegramClientManager.AuthStage.READY) {
            if (announceResult) {
                val detail = telegramState.message.takeIf { it.isNotBlank() }
                    ?: "Status koneksi belum siap."
                showStatus("Sumber Telegram tersimpan, tetapi belum dapat diperbarui. Status ${telegramState.stage}: $detail Buka Manajemen Sumber > Integrasi Telegram untuk memulihkan koneksi.")
            }
            return
        }
        if (telegramSyncJob?.isActive == true) {
            if (onlyPlaylistId == null) {
                pendingAllTelegramRefresh = true
                pendingTelegramPlaylistIds.clear()
            } else if (!pendingAllTelegramRefresh) {
                pendingTelegramPlaylistIds.add(onlyPlaylistId)
            }
            if (announceResult) showStatus("Sumber Telegram masuk antrean pembaruan.")
            return
        }
        telegramSyncJob = viewModelScope.launch {
            if (onlyPlaylistId == null) _isRefreshingAllTelegramSources.value = true
            else _refreshingTelegramPlaylistIds.value = _refreshingTelegramPlaylistIds.value + onlyPlaylistId
            try {
                val added = TelegramCatalogSync.run(
                    getApplication<Application>(),
                    database,
                    profileId,
                    onlyPlaylistId
                )
                val telegramPlaylists = sourcePlaylistDao.getForProfile(profileId)
                    .filter { it.sourceType.startsWith("TELEGRAM", ignoreCase = true) }
                val affectedPlaylists = if (onlyPlaylistId == null) telegramPlaylists
                    else telegramPlaylists.filter { it.id == onlyPlaylistId }
                // Reconcile the displayed playlist counts from the persisted rows after sync.
                // The catalog sync already inserts new posts; this makes the UI count authoritative.
                val totalMedia = affectedPlaylists.sumOf { playlist ->
                    val persistedCount = mediaDao.countForPlaylist(playlist.id)
                    sourcePlaylistDao.updateCount(playlist.id, persistedCount)
                    persistedCount
                }
                if (added > 0 && authManager.currentUser != null) {
                    runCatching { syncToCloud() }
                }
                if (announceResult) {
                    val target = if (onlyPlaylistId == null) "semua sumber Telegram" else
                        affectedPlaylists.firstOrNull()?.name ?: "sumber Telegram"
                    showStatus(TelegramCatalogSync.formatRefreshSummary(target, added, totalMedia))
                }
            } catch (error: Exception) {
                Log.w("NSiO.TelegramSync", "Telegram refresh failed", error)
                if (announceResult) showStatus("Gagal memperbarui Telegram: ${error.localizedMessage ?: "periksa koneksi dan akses akun"}. Media yang sudah tersimpan tetap dipertahankan.")
            } finally {
                if (onlyPlaylistId == null) _isRefreshingAllTelegramSources.value = false
                else _refreshingTelegramPlaylistIds.value = _refreshingTelegramPlaylistIds.value - onlyPlaylistId
                telegramSyncJob = null
                val refreshAllNext = pendingAllTelegramRefresh
                val nextPlaylistId = if (refreshAllNext) null else pendingTelegramPlaylistIds.firstOrNull()
                if (refreshAllNext) {
                    pendingAllTelegramRefresh = false
                    pendingTelegramPlaylistIds.clear()
                } else if (nextPlaylistId != null) {
                    pendingTelegramPlaylistIds.remove(nextPlaylistId)
                }
                if (refreshAllNext || nextPlaylistId != null) {
                    startTelegramPlaylistRefresh(nextPlaylistId, announceResult = false)
                }
            }
        }
    }

    /** Persist one selected Telegram post as a durable item in its Telegram playlist. */
    fun addTelegramMediaToPlaylist(
        media: TelegramClientManager.TelegramMedia,
        sourceUrl: String,
        sourceName: String,
        onFinished: (Boolean) -> Unit = {}
    ) {
        val profileId = _activeProfile.value?.id ?: run { showStatus("Profil aktif tidak ditemukan"); onFinished(false); return }
        if (_isImportingLocalFile.value) { showStatus("Impor media sedang berjalan."); onFinished(false); return }
        val mediaId = "telegram:$profileId:${media.chatId}:${media.messageId}"
        viewModelScope.launch {
            _isImportingLocalFile.value = true
            var success = false
            try {
                if (mediaDao.getMediaListForProfile(profileId).any { it.id == mediaId }) {
                    showStatus("Postingan ini sudah ada di playlist Telegram.")
                    success = true
                    return@launch
                }
                val cleanSourceUrl = sourceUrl.trim()
                val thumbnailUrl = if (media.thumbnailFileId > 0) {
                    val thumbnailPath = kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                        TelegramClientManager.downloadThumbnail(media.thumbnailFileId) { path ->
                            if (continuation.isActive) continuation.resume(path)
                        }
                    }
                    thumbnailPath?.let { path ->
                        val source = File(path)
                        val directory = File(getApplication<Application>().filesDir, "telegram/thumbnails").apply { mkdirs() }
                        val target = File(directory, "$mediaId.jpg")
                        runCatching {
                            if (source.isFile && source.length() > 0L) {
                                source.copyTo(target, overwrite = true)
                                TelegramClientManager.deleteDownloadedFile(media.thumbnailFileId)
                                Uri.fromFile(target).toString()
                            } else ""
                        }.getOrDefault("")
                    }.orEmpty()
                } else ""
                val playlist = ensureSourcePlaylist(
                    cleanSourceUrl,
                    sourceName.trim().take(48).ifBlank { "Telegram ${media.chatId}" },
                    "TELEGRAM",
                    profileId
                )
                val item = MediaItem(
                    id = mediaId, profileId = profileId,
                    title = media.caption.takeIf { it.isNotBlank() }?.lineSequence()?.firstOrNull()?.take(120)
                        ?: media.title.ifBlank { if (media.isPhoto) "Foto Telegram" else "Video Telegram" },
                    url = "telegram://media/${media.chatId}/${media.messageId}/${media.fileId}.${resolveTelegramPlaybackFormat(media.mimeType).extension}", thumbnailUrl = thumbnailUrl,
                    type = if (media.isPhoto) "PHOTO" else "VIDEO",
                    sourceType = "TELEGRAM", category = "Telegram",
                    playlistId = playlist.id, sourceUrl = cleanSourceUrl,
                    createdAt = media.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    extraInfo = "chatId=${media.chatId}&messageId=${media.messageId}&fileId=${media.fileId}&mimeType=${media.mimeType}&thumbnailFileId=${media.thumbnailFileId}",
                    caption = media.caption
                )
                mediaDao.insertMedia(item)
                val count = mediaDao.countForPlaylist(playlist.id)
                sourcePlaylistDao.updateCount(playlist.id, count)
                authManager.currentUser?.let { user ->
                    runCatching {
                        cloudRepository.syncSourcePlaylists(user.uid, profileId, listOf(playlist.copy(itemCount = count)))
                        cloudRepository.saveMediaItem(user.uid, item)
                    }.onFailure { showStatus("Media tersimpan di perangkat, tetapi metadata Cloud gagal disinkronkan.") }
                }
                success = true
                showStatus("Media berhasil ditambahkan ke playlist Telegram '${playlist.name}'.")
            } catch (error: Exception) {
                showStatus("Impor Telegram gagal: ${error.localizedMessage ?: "kesalahan tidak diketahui"}")
            } finally {
                _isImportingLocalFile.value = false
                onFinished(success)
            }
        }
    }

    /** Add a multi-selection sequentially so individual imports never race the shared import lock. */
    fun addTelegramMediaBatchToPlaylist(
        mediaItems: List<TelegramClientManager.TelegramMedia>,
        sourceUrl: String,
        sourceName: String,
        onFinished: (Int, Int) -> Unit = { _, _ -> }
    ) {
        val selected = mediaItems.distinctBy { it.messageId }
        if (selected.isEmpty()) {
            showStatus("Belum ada media yang dipilih.")
            onFinished(0, 0)
            return
        }
        viewModelScope.launch {
            var addedOrExisting = 0
            var failed = 0
            for (media in selected) {
                val success = kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { continuation ->
                    addTelegramMediaToPlaylist(media, sourceUrl, sourceName) { result ->
                        if (continuation.isActive) continuation.resume(result)
                    }
                }
                if (success) addedOrExisting++ else failed++
            }
            showStatus(
                if (failed == 0) "$addedOrExisting media pilihan berhasil dipastikan ada di playlist Telegram."
                else "$addedOrExisting media tersimpan; $failed media gagal ditambahkan."
            )
            onFinished(addedOrExisting, failed)
        }
    }

    // --- Link Parsing (B1) ---
    fun parseAndAddLink(url: String, playlistName: String = "", onFinished: (String) -> Unit) {
        val profileId = _activeProfile.value?.id ?: return
        viewModelScope.launch {
            val message = runCatching {
                parseAndAddLinkInternal(url.trim(), profileId, playlistName.trim())
            }.getOrElse { "Error: ${it.localizedMessage ?: "gagal memproses sumber"}" }
            onFinished(message)
        }
    }

    /**
     * Parses and persists one source in the caller's coroutine.
     * Keeping this suspendable lets bulk refresh wait for real completion instead
     * of reporting success while child jobs are still running.
     */
    private fun googleDriveResourceKey(rawUrl: String): String? = runCatching {
        val uri = java.net.URI(rawUrl.trim())
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return@runCatching null
        if (host != "drive.google.com" && host != "docs.google.com") return@runCatching null
        val path = uri.path.orEmpty()
        val query = uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) null else
                java.net.URLDecoder.decode(part.substring(0, separator), "UTF-8") to
                    java.net.URLDecoder.decode(part.substring(separator + 1), "UTF-8")
        }.toMap()
        val folderId = Regex("/folders/([^/]+)").find(path)?.groupValues?.get(1)
        val fileId = Regex("/file/d/([^/]+)|/document/d/([^/]+)|/spreadsheets/d/([^/]+)|/presentation/d/([^/]+)")
            .find(path)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
            ?: query["id"]
        when {
            !folderId.isNullOrBlank() -> "folder:$folderId"
            !fileId.isNullOrBlank() -> "file:$fileId"
            else -> null
        }
    }.getOrNull()

    private fun googleDriveFileId(rawUrl: String): String? = runCatching {
        val uri = java.net.URI(rawUrl.trim())
        if (uri.host.equals("lh3.googleusercontent.com", ignoreCase = true)) {
            val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
            val marker = segments.indexOf("d")
            segments.getOrNull(marker + 1)?.substringBefore("=")?.takeIf(String::isNotBlank)
        } else {
            googleDriveResourceKey(rawUrl)?.takeIf { it.startsWith("file:") }?.removePrefix("file:")
        }
    }.getOrNull()

    private suspend fun parseAndAddLinkInternal(url: String, profileId: String, playlistName: String = ""): String {
        val driveKey = googleDriveResourceKey(url)
        if (driveKey != null) {
            val existingPlaylist = sourcePlaylistDao.getForProfile(profileId)
                .firstOrNull { googleDriveResourceKey(it.url) == driveKey }
            if (existingPlaylist != null) {
                return "Link Google Drive sudah ada di playlist '${existingPlaylist.name}'. Link yang sama tidak ditambahkan ulang."
            }
            if (driveKey.startsWith("file:")) {
                val fileId = driveKey.removePrefix("file:")
                val alreadyImported = mediaDao.getMediaListForProfile(profileId).any { item ->
                    googleDriveFileId(item.url) == fileId ||
                        googleDriveFileId(item.thumbnailUrl) == fileId ||
                        googleDriveFileId(item.sourceUrl) == fileId
                }
                if (alreadyImported) {
                    return "File Google Drive ini sudah ada di daftar media profil ini. Tidak ditambahkan ulang."
                }
            }
        }

        return when (val result = LinkExtractor.parseUrl(url, profileId)) {
            is ParseResult.Single -> {
                val sourceKind = when {
                    result.item.type == "STREAM" -> "STREAM"
                    url.substringBefore('?').endsWith(".json", ignoreCase = true) -> "REPO"
                    MediaSourceClassifier.isGoogleDriveUrl(url) -> "DRIVE"
                    else -> "LINK"
                }
                val playlist = ensureSourcePlaylist(url, playlistName.ifBlank { result.item.title }, sourceKind, profileId, playlistName)
                val item = result.item.copy(
                    sourceType = sourceKind,
                    playlistId = playlist.id,
                    sourceUrl = url
                )
                mediaDao.replacePlaylist(playlist.id, listOf(item))
                sourcePlaylistDao.updateCount(playlist.id, mediaDao.countForPlaylist(playlist.id))
                val cloudWarning = authManager.currentUser?.let { user ->
                    runCatching {
                        sourcePlaylistDao.getForProfile(profileId).firstOrNull { it.id == playlist.id }?.let {
                            cloudRepository.syncSourcePlaylists(user.uid, profileId, listOf(it))
                        }
                        cloudRepository.syncPlaylistToCloud(user.uid, profileId, playlist.id, listOf(item))
                    }.exceptionOrNull()?.let { " Cloud gagal disinkronkan: ${it.localizedMessage ?: "koneksi bermasalah"}" }
                }.orEmpty()
                "Berhasil menambahkan: ${result.item.title}.$cloudWarning"
            }
            is ParseResult.Multiple -> {
                // A successful HTTP response with an empty/invalid parse must not
                // replace the existing playlist with an empty list.
                if (result.items.isEmpty()) {
                    return "Error: sumber berhasil dibuka tetapi tidak berisi media yang valid; data playlist lama dipertahankan."
                }
                val sourceKind = when {
                    result.title.startsWith("M3U", ignoreCase = true) -> "STREAM"
                    MediaSourceClassifier.isGoogleDriveUrl(url) -> "DRIVE"
                    else -> "REPO"
                }
                val existingMedia = if (sourceKind == "DRIVE") mediaDao.getMediaListForProfile(profileId) else emptyList()
                val existingDriveIds = existingMedia.flatMap { item ->
                    listOfNotNull(googleDriveFileId(item.url), googleDriveFileId(item.thumbnailUrl), googleDriveFileId(item.sourceUrl))
                }.toSet()
                val uniqueParsedItems = if (sourceKind == "DRIVE") {
                    result.items.distinctBy { googleDriveFileId(it.url) ?: it.url }
                        .filter { item ->
                            val fileId = googleDriveFileId(item.url)
                            fileId == null || fileId !in existingDriveIds
                        }
                } else result.items
                val skippedDuplicates = result.items.size - uniqueParsedItems.size
                if (uniqueParsedItems.isEmpty()) {
                    return "Semua ${result.items.size} media dari folder Google Drive sudah ada. Tidak ada duplikat yang ditambahkan."
                }
                val playlist = ensureSourcePlaylist(
                    url,
                    playlistNameFromUrl(url, result.title),
                    sourceKind,
                    profileId,
                    playlistName
                )
                val items = uniqueParsedItems.map {
                    it.copy(sourceType = sourceKind, playlistId = playlist.id, sourceUrl = url)
                }
                mediaDao.replacePlaylist(playlist.id, items)
                sourcePlaylistDao.updateCount(playlist.id, mediaDao.countForPlaylist(playlist.id))
                val cloudWarning = authManager.currentUser?.let { user ->
                    runCatching {
                        sourcePlaylistDao.getForProfile(profileId).firstOrNull { it.id == playlist.id }?.let {
                            cloudRepository.syncSourcePlaylists(user.uid, profileId, listOf(it))
                        }
                        cloudRepository.syncPlaylistToCloud(user.uid, profileId, playlist.id, items)
                    }.exceptionOrNull()?.let { " Cloud gagal disinkronkan: ${it.localizedMessage ?: "koneksi bermasalah"}" }
                }.orEmpty()
                "${items.size} item berhasil ditambahkan (${result.title})" +
                    (if (skippedDuplicates > 0) "; $skippedDuplicates media duplikat dilewati." else ".") +
                    cloudWarning
            }
            is ParseResult.Error -> "Error: ${result.message}"
        }
    }

    private suspend fun ensureSourcePlaylist(
        url: String,
        name: String,
        sourceType: String,
        profileId: String,
        preferredName: String = ""
    ): SourcePlaylist {
        val existing = sourcePlaylistDao.findByUrl(profileId, url)
        if (existing != null) {
            val cleanName = preferredName.trim().take(48)
            if (cleanName.isNotEmpty() && cleanName != existing.name) {
                return existing.copy(name = cleanName, updatedAt = System.currentTimeMillis())
                    .also { sourcePlaylistDao.update(it) }
            }
            return existing
        }
        return SourcePlaylist(
            id = UUID.randomUUID().toString(), profileId = profileId,
            name = preferredName.trim().take(48).ifBlank { name.ifBlank { playlistNameFromUrl(url, "Playlist") } }, url = url,
            sourceType = sourceType
        ).also { sourcePlaylistDao.insert(it) }
    }

    private fun playlistNameFromUrl(url: String, fallback: String): String = runCatching {
        java.net.URI(url).host?.removePrefix("www.")?.ifBlank { null } ?: fallback
    }.getOrDefault(fallback)

    fun renameSourcePlaylist(playlist: SourcePlaylist, newName: String) {
        viewModelScope.launch {
            val cleanName = newName.trim().take(48)
            if (cleanName.isNotEmpty()) {
                val updatedPlaylist = playlist.copy(name = cleanName, updatedAt = System.currentTimeMillis())
                sourcePlaylistDao.update(updatedPlaylist)
                val cloudSyncFailed = authManager.currentUser?.let { user ->
                    runCatching {
                        cloudRepository.syncSourcePlaylists(user.uid, updatedPlaylist.profileId, listOf(updatedPlaylist))
                    }.isFailure
                } ?: false
                showStatus(
                    if (cloudSyncFailed) "Nama playlist diubah di perangkat, tetapi sinkronisasi Cloud gagal"
                    else "Nama playlist diubah menjadi '$cleanName'"
                )
            } else {
                showStatus("Nama playlist tidak boleh kosong")
            }
        }
    }

    fun deleteSourcePlaylist(playlist: SourcePlaylist) {
        viewModelScope.launch {
            val profileItems = mediaDao.getMediaListForProfile(playlist.profileId)
                .filter { it.playlistId == playlist.id }
            val localCleanupWarnings = mutableListOf<String>()
            val isTelegramPlaylist = playlist.sourceType.startsWith("TELEGRAM", true)
            if (isTelegramPlaylist) {
                val app = getApplication<Application>()
                val chatId = playlist.url.removePrefix("telegram://chat/").toLongOrNull()
                val thumbnailDirectories = listOf(
                    File(app.cacheDir, "telegram/thumbnails"),
                    File(app.filesDir, "telegram/thumbnails")
                ).map { it.canonicalFile }.toSet()
                val importedDirectory = File(app.filesDir, "telegram/imported").canonicalFile
                profileItems.forEach { item ->
                    val thumbnail = runCatching { Uri.parse(item.thumbnailUrl) }.getOrNull()
                    val file = thumbnail?.takeIf { it.scheme == "file" }?.path?.let(::File)
                    val canonical = file?.let { runCatching { it.canonicalFile }.getOrNull() }
                    if (canonical != null && canonical.isFile &&
                        canonical.parentFile?.let { it in thumbnailDirectories } == true &&
                        mediaDao.countOtherReferencesToThumbnail(item.thumbnailUrl, item.id) == 0
                    ) {
                        if (!canonical.delete() && canonical.exists()) localCleanupWarnings += "thumbnail ${canonical.name} gagal dihapus"
                    }
                    // Also remove a partially written thumbnail whose DB URL was never committed.
                    thumbnailDirectories.forEach { directory ->
                        val expectedThumbnail = runCatching { File(directory, "${item.id}.jpg").canonicalFile }.getOrNull()
                        if (expectedThumbnail != null && expectedThumbnail.isFile &&
                            expectedThumbnail.parentFile == directory &&
                            mediaDao.countOtherReferencesToThumbnail(Uri.fromFile(expectedThumbnail).toString(), item.id) == 0
                        ) {
                            if (!expectedThumbnail.delete() && expectedThumbnail.exists()) {
                                localCleanupWarnings += "thumbnail ${expectedThumbnail.name} gagal dihapus"
                            }
                        }
                    }

                    // Remove only legacy Telegram-imported video bodies owned by this playlist.
                    // Never delete user Downloads, arbitrary file:// entries, or shared files.
                    val mediaUri = runCatching { Uri.parse(item.url) }.getOrNull()
                    val mediaFile = mediaUri?.takeIf { it.scheme == "file" }?.path?.let(::File)
                    val canonicalMedia = mediaFile?.let { runCatching { it.canonicalFile }.getOrNull() }
                    if (canonicalMedia != null && canonicalMedia.isFile &&
                        canonicalMedia.parentFile == importedDirectory &&
                        mediaDao.countOtherReferencesToUrl(item.url, item.id) == 0
                    ) {
                        if (!canonicalMedia.delete() && canonicalMedia.exists()) localCleanupWarnings += "file impor ${canonicalMedia.name} gagal dihapus"
                    }
                }
                val otherPlaylists = sourcePlaylistDao.getAll()
                    .filterNot { it.id == playlist.id }
                val avatarStillUsed = otherPlaylists.any { it.thumbnailUrl == playlist.thumbnailUrl }
                val avatarDirectories = listOf(
                    File(app.cacheDir, "telegram/profiles"),
                    File(app.filesDir, "telegram/profiles")
                ).map { it.canonicalFile }.toSet()
                if (!avatarStillUsed) {
                    val avatar = runCatching { Uri.parse(playlist.thumbnailUrl) }.getOrNull()
                    val avatarFile = avatar?.takeIf { it.scheme == "file" }?.path?.let(::File)
                    val canonicalAvatar = avatarFile?.let { runCatching { it.canonicalFile }.getOrNull() }
                    if (canonicalAvatar != null && canonicalAvatar.isFile &&
                        canonicalAvatar.parentFile?.let { it in avatarDirectories } == true
                    ) {
                        if (!canonicalAvatar.delete() && canonicalAvatar.exists()) {
                            localCleanupWarnings += "avatar ${canonicalAvatar.name} gagal dihapus"
                        }
                    }
                }
                // Remove orphaned cached avatar variants for this chat only when no other
                // playlist (including another profile) still points at the same file.
                val otherAvatarUrls = otherPlaylists.mapTo(hashSetOf()) { it.thumbnailUrl }
                chatId?.let { sourceId ->
                    avatarDirectories.forEach { directory ->
                        directory.listFiles()?.filter { it.isFile && it.name.startsWith("$sourceId.") }?.forEach { file ->
                            val url = Uri.fromFile(file).toString()
                            if (url !in otherAvatarUrls && !file.delete() && file.exists()) {
                                localCleanupWarnings += "avatar ${file.name} gagal dihapus"
                            }
                        }
                    }
                }
                val sourceStillUsed = otherPlaylists.any {
                    it.url == playlist.url && it.sourceType.startsWith("TELEGRAM", true)
                }
                // Per-playlist sync checkpoints are no longer needed once this playlist is removed.
                if (!app.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
                        .edit()
                        .remove("last_seen_message_v3_${playlist.id}")
                        .remove("history_backfill_complete_v3_${playlist.id}")
                        .commit()
                ) localCleanupWarnings += "checkpoint playlist Telegram gagal dibersihkan"
                if (!sourceStillUsed) {
                    chatId?.let { id ->
                        val sourceDownloads = database.downloadDao().getTelegramDownloads().filter { download ->
                            download.url.startsWith("telegram://media/$id/") ||
                                download.mediaId.contains(":$id:")
                        }
                        val sourceDownloadIds = sourceDownloads.mapTo(hashSetOf()) { it.id }
                        val otherDownloadPaths = database.downloadDao().getAllDownloadsSnapshot()
                            .filterNot { it.id in sourceDownloadIds }
                            .map { it.localPath }
                            .filter { it.isNotBlank() }
                            .toSet()
                        sourceDownloads.forEach { download ->
                            val localPath = download.localPath
                            val canDeleteLocalFile = localPath.isNotBlank() && localPath !in otherDownloadPaths
                            val cancelResult = runCatching {
                                downloadManager.cancelDownload(download.id, deleteLocalFile = canDeleteLocalFile)
                            }
                            if (cancelResult.isFailure) {
                                localCleanupWarnings += "unduhan Telegram ${download.title} gagal dihentikan; file dipertahankan"
                            } else if (canDeleteLocalFile) {
                                val finalFile = File(localPath)
                                val partialFile = File("$localPath.part")
                                if (finalFile.exists() && !finalFile.delete()) {
                                    localCleanupWarnings += "unduhan Telegram ${finalFile.name} gagal dihapus"
                                }
                                if (partialFile.exists() && !partialFile.delete()) {
                                    localCleanupWarnings += "file sementara Telegram ${partialFile.name} gagal dihapus"
                                }
                            }
                        }
                        val telegramState = app.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
                        val removedFileIds = mutableSetOf<Int>()
                        val retainedFileIds = mutableSetOf<Int>()
                        fun collectTelegramFileIds(extraInfo: String, target: MutableSet<Int>) {
                            extraInfo.split('&').forEach { entry ->
                                val parts = entry.split('=', limit = 2)
                                if (parts.size == 2 && parts[0] == "fileId") {
                                    parts[1].toIntOrNull()?.takeIf { it > 0 }?.let(target::add)
                                }
                            }
                        }
                        profileItems.forEach { collectTelegramFileIds(it.extraInfo, removedFileIds) }
                        val allMediaRows = mediaDao.getAllMediaList()
                        allMediaRows.filterNot { it.playlistId == playlist.id }
                            .filter { it.sourceType.startsWith("TELEGRAM", true) || it.url.startsWith("telegram://", true) }
                            .forEach { collectTelegramFileIds(it.extraInfo, retainedFileIds) }
                        // Candidate metadata now lives in SQLite (not SharedPreferences),
                        // so large Telegram channels cannot overflow a Binder transaction.
                        removedFileIds.addAll(TelegramClientManager.cachedMediaFileIds(app, id))
                        otherPlaylists.asSequence()
                            .filter { it.sourceType.startsWith("TELEGRAM", true) }
                            .mapNotNull { it.url.removePrefix("telegram://chat/").toLongOrNull() }
                            .distinct()
                            .forEach { sourceId ->
                                retainedFileIds.addAll(TelegramClientManager.cachedMediaFileIds(app, sourceId))
                            }
                        removedFileIds.removeAll(retainedFileIds)
                        if (removedFileIds.isNotEmpty()) {
                            val cleanupResult = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                                kotlinx.coroutines.suspendCancellableCoroutine<Pair<Int, Int>> { continuation ->
                                    TelegramClientManager.deleteUnreferencedDownloadedFiles(removedFileIds) { deleted, failed ->
                                        if (continuation.isActive) continuation.resume(deleted to failed)
                                    }
                                }
                            } ?: (0 to removedFileIds.size)
                            if (cleanupResult.second > 0) {
                                localCleanupWarnings += "${cleanupResult.second} file cache TDLib tidak berhasil dihapus"
                            }
                        }
                        if (!app.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
                                .edit().remove("last_seen_message_$id").commit()
                        ) localCleanupWarnings += "checkpoint sumber Telegram gagal dibersihkan"
                        if (!app.getSharedPreferences("telegram_source_photo_ids", Context.MODE_PRIVATE)
                                .edit().remove(id.toString()).commit()
                        ) localCleanupWarnings += "metadata avatar sumber gagal dibersihkan"
                        if (!TelegramClientManager.clearCachedMediaCandidates(app, id)) {
                            localCleanupWarnings += "katalog kandidat Telegram gagal dibersihkan"
                        }
                    }
                }
            }
            val user = authManager.currentUser
            val warnings = mutableListOf<String>().apply { addAll(localCleanupWarnings) }
            var cloudMetadataDeleted = false

            if (user != null) {
                cloudMetadataDeleted = runCatching {
                    cloudRepository.deletePlaylistItems(user.uid, playlist.profileId, playlist.id)
                    cloudRepository.deleteSourcePlaylist(user.uid, playlist.id)
                    true
                }.getOrElse {
                    warnings += "metadata cloud gagal dihapus"
                    false
                }
            } else if (profileItems.isNotEmpty()) {
                warnings += "metadata cloud belum dibersihkan karena akun tidak aktif"
            }

            profileItems.asSequence()
                .filter { it.sourceType == "SERVER" && storageRepository.isFirebaseStorageUrl(it.url) }
                .distinctBy { it.url }
                .forEach { item ->
                    val usedElsewhere = mediaDao.countReferencesOutsidePlaylist(item.url, playlist.id) > 0
                    if (usedElsewhere) return@forEach
                    if (!cloudMetadataDeleted) {
                        warnings += "file Storage '${item.title}' dipertahankan agar metadata cloud tidak rusak"
                    } else {
                        runCatching { storageRepository.deleteOwnedMedia(user!!.uid, item.url) }
                            .onFailure { warnings += "file Storage '${item.title}' gagal dihapus" }
                    }
                }

            database.withTransaction {
                mediaDao.clearPlaylist(playlist.id)
                sourcePlaylistDao.delete(playlist)
            }
            if (_selectedFilter.value == "PLAYLIST:${playlist.id}" || _selectedFilter.value == "TELEGRAM_SOURCE:${playlist.id}") selectFilter("ALL")

            showStatus(
                if (warnings.isEmpty()) "Playlist '${playlist.name}' dan data terkait berhasil dihapus"
                else "Playlist '${playlist.name}' dihapus dari perangkat. Perlu perhatian: ${warnings.distinct().joinToString("; ")}"
            )
        }
    }

    suspend fun persistCloudStreamCatalog(
        entry: com.example.data.plugin.CloudStreamPluginEntry,
        sections: List<com.example.data.plugin.CloudStreamHomeSection>
    ): Int {
        val profileId = _activeProfile.value?.id
            ?: throw IllegalStateException("Profil aktif tidak ditemukan.")
        val pluginId = pluginManager.cloudStreamPluginId(entry)
        val repositoryId = pluginManager.cloudStreamRepositoryId(entry)
        // Keep one media record per provider URL, but retain every home-page section
        // that contains it. This prevents duplicate progress/favorite records while allowing
        // the same title to appear in multiple category rows on Home.
        val fetchedRecords = sections
            .flatMap { section ->
                section.items.map { item -> section to item }
            }
            .groupBy { (section, item) -> "${profileId}|${pluginId}|${item.providerName}|${item.url}" }
            .map { (_, memberships) ->
                val (section, item) = memberships.first()
                val sectionNames = memberships
                    .map { (membershipSection, _) -> membershipSection.sectionName.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                MediaItem(
                    id = MediaRefreshPolicy.cloudStreamId(profileId, pluginId, item.providerName, item.url),
                    profileId = profileId,
                    title = item.title,
                    url = item.url,
                    thumbnailUrl = item.posterUrl.orEmpty(),
                    type = "CLOUDSTREAM",
                    sourceType = "CLOUDSTREAM",
                    category = (sectionNames + listOfNotNull(item.contentType?.takeIf { it.isNotBlank() }) + listOf("language:${entry.language}")).distinct().joinToString(" • ").ifBlank { "CloudStream" },
                    sourceUrl = entry.url,
                    pluginId = pluginId,
                    repositoryId = repositoryId,
                    extraInfo = item.providerName
                )
            }
        if (fetchedRecords.isEmpty()) {
            throw IllegalStateException("Katalog kosong; data terakhir tidak dihapus.")
        }
        val previousRecords = mediaDao.getCloudStreamCatalog(profileId, pluginId)
        val refreshedRecords = MediaRefreshPolicy.mergeCloudStream(
            profileId = profileId,
            pluginId = pluginId,
            incoming = fetchedRecords,
            existing = previousRecords
        )
        // Home catalog can be paginated. Keep cached pages not fetched in this pass,
        // but do not retain legacy-ID rows that were just migrated to profile-scoped IDs.
        val refreshedSourceKeys = refreshedRecords.mapTo(hashSetOf()) {
            "${it.pluginId}|${it.extraInfo}|${it.url}"
        }
        val records = (refreshedRecords + previousRecords.filterNot {
            "${it.pluginId}|${it.extraInfo}|${it.url}" in refreshedSourceKeys
        }).distinctBy { it.id }
        mediaDao.replaceCloudStreamCatalog(profileId, pluginId, records)
        showStatus("Katalog ${entry.name} disimpan: ${records.size} item.")
        return records.size
    }

    /**
     * Loads the next page only for the plugin currently selected in the Home filter.
     * Other installed providers are never queried by this action.
     */
    fun loadMoreCloudStreamCatalogOnHome(pluginId: String) {
        val selectedPluginId = pluginId.trim()
        if (selectedPluginId.isBlank()) return
        if (cloudStreamHomeLoadMoreJob?.isActive == true) return
        if (cloudStreamHomeRefreshJob?.isActive == true) {
            showStatus("Katalog CloudStream sedang diperbarui. Coba lagi sebentar.")
            return
        }
        val profileId = _activeProfile.value?.id ?: return
        val entry = pluginManager.repositories.value
            .asSequence()
            .flatMap { it.plugins.asSequence() }
            .firstOrNull {
                it.status != 0 &&
                    pluginManager.isCloudStreamPluginInstalled(it) &&
                    pluginManager.cloudStreamPluginId(it) == selectedPluginId
            }
        if (entry == null) {
            showStatus("Plugin yang dipilih tidak ditemukan atau belum terpasang.")
            return
        }
        if (cloudStreamHomeHasNext[selectedPluginId] == false) {
            showStatus("Katalog ${entry.name} sudah mencapai halaman terakhir.")
            return
        }
        cloudStreamHomeLoadMoreJob = viewModelScope.launch {
            _isLoadingMoreCloudStreamHome.value = true
            try {
                val nextPage = (cloudStreamHomePages[selectedPluginId] ?: 1) + 1
                val sectionPages = cloudStreamSectionPageRequests(selectedPluginId)
                val requestStartedAt = System.currentTimeMillis()
                runCatching {
                    pluginManager.loadCloudStreamHomePage(
                        entry,
                        nextPage,
                        sectionPages.takeIf { it.isNotEmpty() }
                    )
                }.onSuccess { sections ->
                    if (_activeProfile.value?.id != profileId) return@onSuccess
                    updateCloudStreamSectionPagination(
                        selectedPluginId,
                        sections,
                        requestedPages = sectionPages.takeIf { it.isNotEmpty() }
                    )
                    updateCloudStreamSourceHealth(
                        profileId,
                        selectedPluginId,
                        hasNext = cloudStreamHomeHasNext[selectedPluginId] == true,
                        succeeded = true,
                        responseTimeMs = System.currentTimeMillis() - requestStartedAt
                    )
                    if (sections.isNotEmpty()) {
                        runCatching { persistCloudStreamCatalog(entry, sections) }
                            .onSuccess { showStatus("Katalog ${entry.name} bertambah: $it item.") }
                            .onFailure { showStatus("Halaman ${entry.name} dimuat tetapi gagal disimpan: ${it.message ?: "kesalahan penyimpanan"}") }
                    } else {
                        showStatus("Tidak ada item baru dari katalog ${entry.name}.")
                    }
                }.onFailure { error ->
                    updateCloudStreamSourceHealth(
                        profileId,
                        selectedPluginId,
                        error = error.localizedMessage ?: "Gagal memuat halaman berikutnya",
                        responseTimeMs = System.currentTimeMillis() - requestStartedAt
                    )
                    showStatus("Gagal memuat halaman ${entry.name}; cache lama tetap digunakan.")
                }
            } finally {
                _isLoadingMoreCloudStreamHome.value = false
                cloudStreamHomeLoadMoreJob = null
            }
        }
    }

    /**
     * Retry one failed provider without restarting healthy providers or clearing its cached items.
     */
    fun refreshCloudStreamPluginOnHome(pluginId: String) {
        val profileId = _activeProfile.value?.id ?: return
        if (cloudStreamHomeRefreshJob?.isActive == true || cloudStreamHomeLoadMoreJob?.isActive == true ||
            _refreshingCloudStreamPluginId.value != null) {
            showStatus("Katalog CloudStream sedang diproses. Coba lagi sebentar.")
            return
        }
        val entry = pluginManager.repositories.value
            .flatMap { it.plugins }
            .firstOrNull {
                it.status != 0 &&
                    pluginManager.isCloudStreamPluginInstalled(it) &&
                    pluginManager.cloudStreamPluginId(it) == pluginId
            }
        if (entry == null) {
            showStatus("Plugin tidak ditemukan atau belum terpasang.")
            return
        }
        viewModelScope.launch {
            _refreshingCloudStreamPluginId.value = pluginId
            try {
                val requestStartedAt = System.currentTimeMillis()
                runCatching { pluginManager.loadCloudStreamHomePage(entry, 1) }
                    .onSuccess { sections ->
                        if (_activeProfile.value?.id != profileId) return@onSuccess
                        updateCloudStreamSectionPagination(pluginId, sections, reset = true)
                        updateCloudStreamSourceHealth(profileId, pluginId, hasNext = cloudStreamHomeHasNext[pluginId] == true, succeeded = true, responseTimeMs = System.currentTimeMillis() - requestStartedAt)
                        if (sections.isNotEmpty()) {
                            runCatching { persistCloudStreamCatalog(entry, sections) }
                                .onSuccess { showStatus("Sumber ${entry.name} pulih: $it item diperbarui.") }
                                .onFailure { showStatus("Sumber ${entry.name} berhasil dimuat, tetapi cache gagal disimpan: ${it.localizedMessage ?: "kesalahan penyimpanan"}") }
                        } else {
                            showStatus("Sumber ${entry.name} merespons, tetapi belum memiliki konten.")
                        }
                    }
                    .onFailure { error ->
                        updateCloudStreamSourceHealth(profileId, pluginId, error = error.localizedMessage ?: "Gagal memuat katalog", responseTimeMs = System.currentTimeMillis() - requestStartedAt)
                        showStatus("Sumber ${entry.name} masih bermasalah. Cache lama tetap dipertahankan.")
                    }
            } finally {
                _refreshingCloudStreamPluginId.value = null
            }
        }
    }
    fun refreshRepository(repo: com.example.data.plugin.RepoManifest) {
        viewModelScope.launch {
            runCatching { pluginManager.refreshRepositoryCatalog(repo) }
                .onSuccess { updated ->
                    showStatus("Katalog ${updated.name} diperbarui: ${updated.plugins.size} plugin ditemukan. Pasang dan aktifkan .cs3 dari katalog untuk menggunakan providernya.")
                }
                .onFailure { error ->
                    showStatus("Gagal memperbarui katalog: ${error.localizedMessage ?: "periksa URL dan koneksi"}")
                }
        }
    }

    /**
     * Manual refresh from the plugin screen: updates the curated repository list, every
     * saved repository, then only the plugins the user already installed.
     */
    fun refreshAllRepositoriesAndPlugins() {
        if (pluginCatalogRefreshJob?.isActive == true) return
        if (pluginManager.isRefreshingRepositoryCatalog.value) return
        pluginCatalogRefreshJob = viewModelScope.launch {
            runCatching { pluginManager.refreshAllRepositoriesAndPlugins() }
                .onSuccess { summary -> showStatus(summary.message) }
                .onFailure { error ->
                    showStatus("Gagal memperbarui repo dan plugin: ${error.localizedMessage ?: "periksa koneksi"}")
                }
        }
    }

    /** Refresh on tab entry only when the last successful sync is older than an hour. */
    fun refreshRepositoriesIfStale() {
        if (pluginCatalogRefreshJob?.isActive == true) return
        pluginCatalogRefreshJob = viewModelScope.launch {
            runCatching { pluginManager.refreshRepositoriesIfStale() }
                .onFailure { error ->
                    Log.w("NSiO.PluginCatalog", "Auto refresh gagal: ${error.localizedMessage}")
                }
        }
    }

    /**
     * Refreshes the first page of each enabled, installed CloudStream provider when Home opens.
     * Each plugin is isolated; failed or empty responses leave its last saved catalog untouched.
     */
    fun refreshCloudStreamCatalogOnHome(selectedPluginId: String? = null) {
        val profileId = _activeProfile.value?.id ?: return
        if (cloudStreamHomeRefreshJob?.isActive == true) {
            if (selectedPluginId.isNullOrBlank()) return
            cloudStreamHomeRefreshJob?.cancel()
        }
        cloudStreamHomeRefreshJob = viewModelScope.launch {
            _cloudStreamSourceHealth.value = loadCloudStreamSourceHealth(profileId)
            var refreshed = 0
            val failures = mutableListOf<String>()
            try {
                val entries = pluginManager.repositories.value
                    .flatMap { it.plugins }
                    .filter { entry ->
                        entry.status != 0 &&
                            pluginManager.isCloudStreamPluginInstalled(entry) &&
                            (selectedPluginId.isNullOrBlank() ||
                                pluginManager.cloudStreamPluginId(entry) == selectedPluginId)
                    }
                    .distinctBy { pluginManager.cloudStreamPluginId(it) }
                    .filter { entry ->
                        // With no explicit selection, fill only plugins that have no
                        // cached catalogue yet. Selecting a plugin always refreshes it.
                        selectedPluginId != null || mediaDao.getCloudStreamCatalog(
                            profileId, pluginManager.cloudStreamPluginId(entry)
                        ).isEmpty()
                    }
                entries.forEach { entry ->
                    if (_activeProfile.value?.id != profileId) return@forEach
                    val pluginId = pluginManager.cloudStreamPluginId(entry)
                    val requestStartedAt = System.currentTimeMillis()
                    runCatching {
                        pluginManager.loadCloudStreamHomePage(entry, 1)
                    }.onSuccess { sections ->
                        updateCloudStreamSectionPagination(pluginId, sections, reset = true)
                        updateCloudStreamSourceHealth(profileId, pluginId, hasNext = cloudStreamHomeHasNext[pluginId] == true, succeeded = true, responseTimeMs = System.currentTimeMillis() - requestStartedAt)
                        if (_activeProfile.value?.id == profileId && sections.isNotEmpty()) {
                            runCatching { persistCloudStreamCatalog(entry, sections) }
                                .onSuccess { refreshed += it }
                                .onFailure { failures += "${entry.name}: ${it.message ?: "gagal menyimpan"}" }
                        }
                    }.onFailure { error ->
                        updateCloudStreamSourceHealth(profileId, pluginId, error = error.localizedMessage ?: "Gagal memuat katalog", responseTimeMs = System.currentTimeMillis() - requestStartedAt)
                        failures += "${entry.name}: ${error.message ?: "gagal memuat"}"
                    }
                }
                if (refreshed > 0 || failures.isNotEmpty()) {
                    showStatus(
                        when {
                            refreshed > 0 && failures.isEmpty() -> "Katalog CloudStream diperbarui: $refreshed item."
                            refreshed > 0 -> "$refreshed item diperbarui; ${failures.size} plugin gagal, cache lama dipertahankan."
                            else -> "Pembaruan CloudStream gagal; katalog tersimpan tetap digunakan."
                        }
                    )
                }
            } finally {
                cloudStreamHomeRefreshJob = null
            }
        }
    }

    /**
     * Refresh one saved public Drive source. Existing rows are reconciled by stable URL/file ID,
     * so Room keeps their local IDs, playback progress, favorites and TikTod Drive assignments.
     */
    private suspend fun refreshDrivePlaylistInternal(playlist: SourcePlaylist, profileId: String): String {
        if (_activeProfile.value?.id != profileId) return "Error: profil aktif berubah; penyegaran dibatalkan."
        val parsed = LinkExtractor.parseUrl(playlist.url, profileId)
        val incoming = when (parsed) {
            is ParseResult.Single -> listOf(parsed.item)
            is ParseResult.Multiple -> parsed.items
            is ParseResult.Error -> return "Error: ${parsed.message}. Data lama tetap dipertahankan."
        }
        if (incoming.isEmpty()) return "Error: sumber Drive tidak mengembalikan media. Data lama tetap dipertahankan."
        val normalized = incoming.distinctBy { googleDriveFileId(it.url) ?: it.url }.map { item ->
            item.copy(sourceType = "DRIVE", playlistId = playlist.id, sourceUrl = playlist.url)
        }
        if (normalized.isEmpty()) return "Error: tidak ditemukan media Drive yang valid. Data lama tetap dipertahankan."
        // Room merges by stable media URL/type and preserves local ID, progress, duration and favorite state.
        mediaDao.replacePlaylist(playlist.id, normalized)
        val count = mediaDao.countForPlaylist(playlist.id)
        sourcePlaylistDao.updateCount(playlist.id, count)
        val savedItems = mediaDao.getPlaylistItems(playlist.id)
        val cloudWarning = authManager.currentUser?.let { user ->
            runCatching {
                sourcePlaylistDao.getForProfile(profileId).firstOrNull { it.id == playlist.id }?.let {
                    cloudRepository.syncSourcePlaylists(user.uid, profileId, listOf(it))
                }
                cloudRepository.syncPlaylistToCloud(user.uid, profileId, playlist.id, savedItems)
            }.exceptionOrNull()?.let { " Sinkronisasi cloud tertunda: ${it.localizedMessage ?: "koneksi bermasalah"}." }
        }.orEmpty()
        return "Drive '${playlist.name}' diperbarui: ${normalized.size} media ditemukan.$cloudWarning"
    }

    fun refreshDrivePlaylist(playlistId: String) {
        val profileId = _activeProfile.value?.id ?: return
        if (sourceRefreshJob?.isActive == true) { showStatus("Penyegaran sumber sedang berjalan. Tunggu sampai selesai."); return }
        sourceRefreshJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _refreshingDrivePlaylistIds.value = _refreshingDrivePlaylistIds.value + playlistId
            try {
                val playlist = sourcePlaylistDao.getForProfile(profileId).firstOrNull { it.id == playlistId }
                    ?: run { showStatus("Sumber Drive tidak ditemukan."); return@launch }
                showStatus(refreshDrivePlaylistInternal(playlist, profileId))
            } catch (error: Exception) {
                showStatus("Gagal memperbarui sumber Drive: ${error.localizedMessage ?: "koneksi bermasalah"}. Data lama tetap dipertahankan.")
            } finally {
                _refreshingDrivePlaylistIds.value = _refreshingDrivePlaylistIds.value - playlistId
                sourceRefreshJob = null
            }
        }
    }

    fun refreshAllDrivePlaylists() {
        val profileId = _activeProfile.value?.id ?: return
        if (sourceRefreshJob?.isActive == true) { showStatus("Penyegaran sumber sedang berjalan. Tunggu sampai selesai."); return }
        sourceRefreshJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _isRefreshingAllDriveSources.value = true
            val refreshingIds = mutableSetOf<String>()
            try {
                val playlists = sourcePlaylistDao.getForProfile(profileId).filter {
                    it.sourceType.equals("DRIVE", true) || googleDriveResourceKey(it.url) != null
                }
                if (playlists.isEmpty()) { showStatus("Belum ada sumber Google Drive yang tersimpan."); return@launch }
                var success = 0
                val failures = mutableListOf<String>()
                playlists.forEach { playlist ->
                    if (_activeProfile.value?.id != profileId) return@forEach
                    _refreshingDrivePlaylistIds.value = _refreshingDrivePlaylistIds.value + playlist.id
                    refreshingIds += playlist.id
                    val result = runCatching { refreshDrivePlaylistInternal(playlist, profileId) }
                        .getOrElse { "Error: ${it.localizedMessage ?: "gagal membaca sumber"}" }
                    if (result.startsWith("Error:")) failures += "${playlist.name}: ${result.removePrefix("Error: ")}" else success++
                    _refreshingDrivePlaylistIds.value = _refreshingDrivePlaylistIds.value - playlist.id
                }
                showStatus(if (failures.isEmpty()) "$success sumber Google Drive berhasil diperbarui."
                    else "$success sumber berhasil diperbarui; ${failures.size} gagal. Data lama pada sumber yang gagal tetap dipertahankan. ${failures.joinToString(" • ")}")
            } finally {
                _refreshingDrivePlaylistIds.value = _refreshingDrivePlaylistIds.value - refreshingIds
                _isRefreshingAllDriveSources.value = false
                sourceRefreshJob = null
            }
        }
    }
    fun refreshAllSourcePlaylists() {
        val profileId = _activeProfile.value?.id ?: return
        if (sourceRefreshJob?.isActive == true) {
            showStatus("Pembaruan sumber sedang berjalan. Tunggu sampai selesai.")
            return
        }
        sourceRefreshJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val playlists = sourcePlaylistDao.getForProfile(profileId)
                    .filter { it.sourceType == "LINK" || it.sourceType == "STREAM" || it.sourceType == "REPO" || it.sourceType == "DRIVE" }
                if (playlists.isEmpty()) {
                    showStatus("Belum ada playlist sumber untuk diperbarui")
                    return@launch
                }

                var successCount = 0
                val failures = mutableListOf<String>()
                playlists.forEach { playlist ->
                    // A profile switch must not refresh the previous profile into the active UI.
                    if (_activeProfile.value?.id != profileId) return@forEach
                    val result = runCatching {
                        if (playlist.sourceType.equals("DRIVE", true) || googleDriveResourceKey(playlist.url) != null) refreshDrivePlaylistInternal(playlist, profileId)
                        else parseAndAddLinkInternal(playlist.url, profileId)
                    }.getOrElse { "Error: ${it.localizedMessage ?: "gagal memuat sumber"}" }
                    if (result.startsWith("Error:")) failures += "${playlist.name}: $result"
                    else successCount++
                }

                showStatus(
                    if (failures.isEmpty()) "Selesai memperbarui $successCount playlist sumber"
                    else "$successCount playlist berhasil diperbarui, ${failures.size} gagal"
                )
            } finally {
                sourceRefreshJob = null
            }
        }
    }

    // --- File Source (B2) ---
    fun addLocalFileMedia(
        title: String,
        fileUri: String,
        isPhoto: Boolean,
        onFinished: (Boolean) -> Unit = {}
    ) {
        val currentProfileId = _activeProfile.value?.id ?: run {
            showStatus("Profil aktif tidak ditemukan")
            onFinished(false)
            return
        }
        val rawUri = fileUri.trim()
        if (rawUri.isBlank()) {
            showStatus("Pilih file terlebih dahulu")
            onFinished(false)
            return
        }
        val parsedUri = Uri.parse(rawUri)
        val normalizedUri = when (parsedUri.scheme?.lowercase()) {
            "content", "file" -> parsedUri.toString()
            null -> if (rawUri.startsWith("/")) Uri.fromFile(File(rawUri)).toString() else null
            else -> null
        }
        if (normalizedUri == null) {
            showStatus("Sumber file harus berupa URI lokal atau path perangkat, bukan URL internet")
            onFinished(false)
            return
        }
        if (_isImportingLocalFile.value) {
            showStatus("Impor file sedang berjalan. Tunggu sampai selesai.")
            onFinished(false)
            return
        }

        viewModelScope.launch {
            _isImportingLocalFile.value = true
            var success = false
            try {
                val playlist = ensureSourcePlaylist(
                    normalizedUri,
                    title.ifBlank { "File Lokal" },
                    "FILE",
                    currentProfileId
                )
                val newItem = MediaItem(
                    id = UUID.randomUUID().toString(),
                    profileId = currentProfileId,
                    title = title.ifBlank { "File Lokal" },
                    url = normalizedUri,
                    thumbnailUrl = if (isPhoto) normalizedUri else "",
                    type = if (isPhoto) "PHOTO" else "VIDEO",
                    sourceType = "FILE",
                    category = "Penyimpanan Lokal",
                    playlistId = playlist.id,
                    sourceUrl = normalizedUri
                )
                mediaDao.insertMedia(newItem)
                sourcePlaylistDao.updateCount(playlist.id, mediaDao.countForPlaylist(playlist.id))
                success = true
                val cloudFailed = authManager.currentUser?.let { user ->
                    runCatching { cloudRepository.saveMediaItem(user.uid, newItem) }.isFailure
                } ?: false
                showStatus(
                    if (cloudFailed) "File ditambahkan ke perangkat, tetapi metadata Cloud gagal disinkronkan"
                    else "File lokal berhasil ditambahkan ke beranda"
                )
            } catch (e: Exception) {
                showStatus("Gagal menambahkan file: ${e.localizedMessage ?: "URI tidak dapat dibaca"}")
            } finally {
                _isImportingLocalFile.value = false
                onFinished(success)
            }
        }
    }

    /** Rename the catalog title only; the original Drive file and URL remain untouched. */
    fun renameMedia(item: MediaItem, newName: String) {
        viewModelScope.launch {
            val cleanName = newName.trim().take(180)
            if (cleanName.isBlank()) {
                showStatus("Nama media tidak boleh kosong")
                return@launch
            }
            if (cleanName == item.title) return@launch
            val updated = item.copy(title = cleanName)
            mediaDao.updateMedia(updated)
            val cloudSyncFailed = authManager.currentUser?.let { user ->
                runCatching { cloudRepository.saveMediaItem(user.uid, updated) }.isFailure
            } ?: false
            showStatus(
                if (cloudSyncFailed) "Nama media diubah di perangkat, tetapi sinkronisasi Cloud gagal"
                else "Nama media diubah menjadi '$cleanName'"
            )
        }
    }

    fun toggleFavorite(item: MediaItem) {
        viewModelScope.launch {
            val updated = item.copy(isFavorite = !item.isFavorite)
            mediaDao.updateMedia(updated)
            authManager.currentUser?.let { user ->
                try { cloudRepository.saveMediaItem(user.uid, updated) } catch (_: Exception) {}
            }
            showStatus(if (updated.isFavorite) "Disimpan ke Favorit" else "Dihapus dari Favorit")
        }
    }

    fun deleteMedia(item: MediaItem) {
        viewModelScope.launch {
            val user = authManager.currentUser
            var storageMessage: String? = null
            var cloudMessage: String? = null
            var storageDeleted = false
            val isFirebaseFile = item.sourceType == "SERVER" &&
                storageRepository.isFirebaseStorageUrl(item.url)

            var cloudMetadataDeleted = false
            if (user != null) {
                try {
                    cloudRepository.deleteMediaItem(user.uid, item.id)
                    cloudMetadataDeleted = true
                } catch (e: Exception) {
                    cloudMessage = e.localizedMessage ?: "metadata cloud gagal dihapus"
                }
            } else {
                cloudMessage = "metadata cloud belum dibersihkan karena akun tidak aktif"
            }

            if (isFirebaseFile) {
                val usedElsewhere = mediaDao.countOtherReferencesToUrl(item.url, item.id) > 0
                if (usedElsewhere) {
                    storageMessage = "file Firebase dipertahankan karena masih dipakai media lain"
                } else if (!cloudMetadataDeleted) {
                    storageMessage = "file Firebase dipertahankan agar metadata cloud tidak menunjuk file yang hilang"
                } else {
                    try {
                        storageRepository.deleteOwnedMedia(user!!.uid, item.url)
                        storageDeleted = true
                    } catch (e: Exception) {
                        storageMessage = e.localizedMessage ?: "file Firebase tidak dapat dihapus"
                    }
                }
            }

            // Local removal is always allowed; remote failures are reported so the user
            // knows that a Storage object or cloud record may still need attention.
            mediaDao.deleteMedia(item)
            if (item.playlistId.isNotBlank()) {
                val remainingCount = mediaDao.countForPlaylist(item.playlistId)
                sourcePlaylistDao.updateCount(item.playlistId, remainingCount)
                if (user != null) {
                    val updatedPlaylist = sourcePlaylistDao.getForProfile(item.profileId)
                        .firstOrNull { it.id == item.playlistId }
                    if (updatedPlaylist != null) {
                        runCatching {
                            cloudRepository.syncSourcePlaylists(user.uid, item.profileId, listOf(updatedPlaylist))
                        }.onFailure {
                            cloudMessage = listOfNotNull(cloudMessage, "metadata playlist gagal diperbarui").joinToString("; ")
                        }
                    }
                }
            }
            val details = listOfNotNull(
                storageMessage?.let { "Storage: $it" },
                cloudMessage?.let { "Cloud: $it" }
            )
            if (details.isEmpty()) {
                val remoteNote = when {
                    storageDeleted -> " dan Firebase Storage"
                    item.sourceType == "SERVER" && !isFirebaseFile -> ". File eksternal tetap berada di server asal"
                    else -> ""
                }
                showStatus("Media '${item.title}' dihapus dari perangkat$remoteNote")
            } else {
                showStatus("Media '${item.title}' dihapus dari perangkat. " + details.joinToString("; "))
            }
        }
    }

    /**
     * Resolve a saved or freshly searched CloudStream item for an independent Multiview slot.
     * Uses the installed plugin runtime already owned by NSiO.
     */
    suspend fun resolveCloudStreamForMultiview(item: MediaItem): List<com.example.data.plugin.CloudStreamStream> {
        require(item.sourceType == "CLOUDSTREAM") { "Item bukan sumber CloudStream." }
        require(item.pluginId.isNotBlank()) { "ID plugin asal tidak tersedia." }
        val entry = pluginManager.findCloudStreamPlugin(item.pluginId)
            ?: throw IllegalStateException("Plugin asal tidak ditemukan atau belum terpasang.")
        val metadata = runCatching { org.json.JSONObject(item.extraInfo) }.getOrNull()
        val providerName: String = metadata?.optString("providerName")
            ?.takeIf { it.isNotBlank() }
            ?: item.extraInfo.takeIf { metadata == null && it.isNotBlank() }
            ?: throw IllegalStateException("Nama provider CloudStream tidak tersedia.")
        val playbackData = metadata?.optString("playbackData")
            ?.takeIf { it.isNotBlank() }
            ?: run {
                val content = pluginManager.loadCloudStreamContent(entry, providerName, item.url)
                content.dataUrl?.takeIf { it.isNotBlank() }
                    ?: content.episodes.firstOrNull()?.data?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Provider tidak menyediakan data pemutaran.")
            }
        return pluginManager.loadCloudStreamLinks(entry, providerName, playbackData)
            .filter { it.url.isNotBlank() }
            .distinctBy { it.url to it.referer }
            .sortedWith(compareByDescending<com.example.data.plugin.CloudStreamStream> { it.quality }.thenBy { it.name })
            .also { streams ->
                if (streams.isEmpty()) throw IllegalStateException("Plugin tidak menemukan stream yang dapat diputar.")
            }
    }

    // --- Player Management ---
    /**
     * Opens NSiO's normal PlayerScreen for a resolved external/CloudStream stream.
     * CloudStream items are transient and are not persisted as Room media records.
     */
    fun playExternalStream(
        url: String,
        title: String,
        requestHeaders: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        sourceUrl: String = ""
    ) {
        require(url.isNotBlank()) { "URL stream kosong." }
        val displayTitle = title.ifBlank { "Streaming" }
        _currentlyPlaying.value = MediaItem(
            id = "external-stream:${java.util.UUID.randomUUID()}",
            profileId = _activeProfile.value?.id ?: "external-stream",
            title = displayTitle,
            url = url,
            type = "STREAM",
            sourceType = "CLOUDSTREAM",
            sourceUrl = sourceUrl
        )
        player.playWithMimeType(
            url = url,
            title = displayTitle,
            requestHeaders = requestHeaders,
            mimeType = mimeType
        )
    }

    /**
     * Resolves the best CloudStream film source in ViewModel scope so navigation to
     * PlayerScreen cannot cancel provider work when the detail composable is disposed.
     */
    fun playCloudStreamFilmImmediately(
        entry: com.example.data.plugin.CloudStreamPluginEntry,
        contentUrl: String,
        providerName: String,
        playbackData: String,
        title: String,
        posterUrl: String?,
        durationMs: Long = 0L,
        skipMetadata: Map<String, String> = emptyMap()
    ) {
        beginCloudStreamPlaybackPreparation(contentUrl, title, posterUrl, "CloudStream • Film")
        viewModelScope.launch {
            runCatching {
                val playable = pluginManager.loadCloudStreamLinks(entry, providerName, playbackData)
                    .filter { it.url.isNotBlank() }
                val stream = playable.maxByOrNull { it.quality }
                    ?: throw IllegalStateException("Provider belum menemukan sumber film yang dapat diputar.")
                val headers = stream.headers.toMutableMap().apply {
                    if (stream.referer.isNotBlank() && keys.none { it.equals("Referer", true) }) {
                        put("Referer", stream.referer)
                    }
                }
                val streamType = stream.streamType.substringAfterLast('.').uppercase()
                val extension = runCatching {
                    java.net.URI(stream.url).path.substringAfterLast('.', "").uppercase()
                }.getOrDefault("")
                val mimeType = when {
                    streamType.contains("M3U8") || streamType.contains("HLS") || extension == "M3U8" -> "application/x-mpegURL"
                    streamType.contains("DASH") || streamType == "MPD" || extension == "MPD" -> "application/dash+xml"
                    streamType.contains("WEBM") || extension == "WEBM" -> "video/webm"
                    streamType.contains("MKV") || streamType.contains("MATROSKA") || extension == "MKV" -> "video/x-matroska"
                    streamType.contains("MP4") || streamType.contains("VIDEO") || extension == "MP4" -> "video/mp4"
                    else -> null
                }
                playCloudStreamEpisode(
                    entry = entry,
                    contentUrl = contentUrl,
                    providerName = providerName,
                    playbackData = playbackData,
                    title = title,
                    posterUrl = posterUrl,
                    durationMs = durationMs,
                    streamUrl = stream.url,
                    requestHeaders = headers,
                    mimeType = mimeType,
                    externalSubtitles = stream.subtitles,
                    extractorData = stream.extractorData,
                    videoInterceptor = stream.videoInterceptor,
                    availablePluginStreams = playable,
                    category = "CloudStream • Film",
                    skipMetadata = skipMetadata
                )
            }.onFailure { error ->
                cancelCloudStreamPlaybackPreparation(
                    error.localizedMessage ?: "Gagal mengambil sumber film dari plugin."
                )
            }
        }
    }

    fun playCloudStreamTrailerFromPlugin(
        entry: com.example.data.plugin.CloudStreamPluginEntry,
        providerName: String,
        trailer: com.example.data.plugin.CloudStreamTrailer,
        title: String,
        posterUrl: String?
    ) {
        beginCloudStreamPlaybackPreparation(trailer.url, "Trailer • $title", posterUrl, "CloudStream • Trailer")
        viewModelScope.launch {
            runCatching {
                pluginManager.resolveCloudStreamTrailer(entry, providerName, trailer)
                    .sortedWith(compareByDescending<com.example.data.plugin.CloudStreamStream> { it.quality })
                    .firstOrNull()
                    ?: throw IllegalStateException("Extractor tidak menghasilkan stream trailer.")
            }.onSuccess { stream ->
                playCloudStreamTrailer(title, posterUrl, stream)
            }.onFailure { error ->
                cancelCloudStreamPlaybackPreparation(
                    "Trailer gagal disiapkan: ${error.localizedMessage ?: "stream tidak tersedia"}"
                )
            }
        }
    }

    /**
     * Saves a stable, episode-specific CloudStream history item before playback.
     * The original provider URL and playback data are retained so resume can
     * re-resolve a fresh stream URL after temporary CDN links expire.
     */
    fun playCloudStreamEpisode(
        entry: com.example.data.plugin.CloudStreamPluginEntry,
        contentUrl: String,
        providerName: String,
        playbackData: String,
        title: String,
        posterUrl: String?,
        durationMs: Long = 0L,
        streamUrl: String,
        requestHeaders: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        externalSubtitles: List<com.example.data.plugin.CloudStreamSubtitle> = emptyList(),
        extractorData: String? = null,
        videoInterceptor: okhttp3.Interceptor? = null,
        availablePluginStreams: List<com.example.data.plugin.CloudStreamStream> = emptyList(),
        category: String = "CloudStream • Episode",
        skipMetadata: Map<String, String> = emptyMap()
    ) {
        val profileId = _activeProfile.value?.id ?: run {
            _currentlyPlaying.value = null
            _playbackPreparationMessage.value = null
            showStatus("Profil aktif tidak ditemukan.")
            return
        }
        if (contentUrl.isBlank() || providerName.isBlank() || playbackData.isBlank() || streamUrl.isBlank()) {
            _currentlyPlaying.value = null
            _playbackPreparationMessage.value = null
            showStatus("Informasi episode CloudStream belum lengkap.")
            return
        }
        if (_playbackPreparationMessage.value == null) {
            beginCloudStreamPlaybackPreparation(contentUrl, title, posterUrl, category)
        }
        viewModelScope.launch {
            runCatching {
                val pluginId = pluginManager.cloudStreamPluginId(entry)
                val repositoryId = pluginManager.cloudStreamRepositoryId(entry)
                val stableKey = "$profileId|$pluginId|$providerName|$contentUrl|$playbackData"
                val mediaId = UUID.nameUUIDFromBytes(stableKey.toByteArray(Charsets.UTF_8)).toString()
                // History storage must never block playback when the local/cloud store is unavailable.
                val previous = runCatching {
                    mediaDao.getMediaListForProfile(profileId).firstOrNull { it.id == mediaId }
                }.getOrNull()
                val metadata = org.json.JSONObject()
                    .put("kind", "cloudstream_episode")
                    .put("providerName", providerName)
                    .put("playbackData", playbackData)
                    .put("skipMetadata", org.json.JSONObject(skipMetadata.filterValues { it.isNotBlank() }))
                    .toString()
                val item = MediaItem(
                    id = mediaId,
                    profileId = profileId,
                    title = title.ifBlank { "CloudStream Episode" },
                    url = contentUrl,
                    thumbnailUrl = posterUrl.orEmpty(),
                    type = "CLOUDSTREAM",
                    sourceType = "CLOUDSTREAM",
                    category = category,
                    sourceUrl = entry.url,
                    pluginId = pluginId,
                    repositoryId = repositoryId,
                    // A completed episode starts from zero when the user chooses to watch it again.
                    progressMs = previous?.let { saved ->
                        if (saved.durationMs > 0L && saved.progressMs >= (saved.durationMs * 0.95).toLong()) 0L
                        else saved.progressMs.coerceAtLeast(0L)
                    } ?: 0L,
                    durationMs = maxOf(previous?.durationMs ?: 0L, durationMs.coerceAtLeast(0L)),
                    lastWatchedAt = previous?.lastWatchedAt ?: 0L,
                    isFavorite = previous?.isFavorite ?: false,
                    createdAt = previous?.createdAt ?: System.currentTimeMillis(),
                    extraInfo = metadata
                )
                _currentlyPlaying.value = item
                _playbackPreparationMessage.value = null
                syncPlaybackQueue(item)
                player.playWithMimeType(
                    url = streamUrl,
                    title = item.title,
                    startPositionMs = item.progressMs.coerceAtLeast(0L),
                    requestHeaders = requestHeaders,
                    mimeType = mimeType,
                    externalSubtitles = externalSubtitles,
                    videoInterceptor = videoInterceptor,
                    pluginStreams = availablePluginStreams,
                    mediaCacheKey = item.sourceType + ":" + item.id
                )
                cloudStreamVerifierJob?.cancel()
                cloudStreamVerifierJob = if (!extractorData.isNullOrBlank()) {
                    viewModelScope.launch {
                        runCatching {
                            pluginManager.runCloudStreamExtractorVerifier(entry, providerName, extractorData)
                        }
                    }
                } else null
                startPlaybackProgressPersistence(item)
                val historySaved = runCatching { mediaDao.insertMedia(item) }.isSuccess
                authManager.currentUser?.let { user ->
                    runCatching { cloudRepository.saveMediaItem(user.uid, item) }
                }
                showStatus(
                    if (historySaved) "Permintaan putar ${item.title} dikirim. Riwayat episode tersimpan."
                    else "Permintaan putar ${item.title} dikirim. Riwayat lokal gagal disimpan."
                )
            }.onFailure { error ->
                if (_currentlyPlaying.value?.id?.startsWith("cloudstream-preparing:") == true) {
                    _currentlyPlaying.value = null
                    _playbackPreparationMessage.value = null
                }
                showStatus("Gagal menyiapkan pemutaran episode: ${error.localizedMessage ?: "kesalahan database"}")
            }
        }
    }

    private fun playCloudStreamMedia(item: MediaItem) {
        viewModelScope.launch {
            runCatching {
                kotlinx.coroutines.withTimeout(45_000L) {
                val entry = pluginManager.findCloudStreamPlugin(item.pluginId)
                    ?: throw IllegalStateException("Plugin asal tidak ditemukan atau belum terpasang.")
                val metadata = runCatching { org.json.JSONObject(item.extraInfo) }.getOrNull()
                val providerName = metadata?.optString("providerName")
                    ?.takeIf { it.isNotBlank() } ?: item.extraInfo
                val content = pluginManager.loadCloudStreamContent(entry, providerName, item.url)
                val playbackData = metadata?.optString("playbackData")
                    ?.takeIf { it.isNotBlank() }
                    ?: content.dataUrl?.takeIf { it.isNotBlank() }
                    ?: content.episodes.firstOrNull()?.data?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Provider tidak menyediakan data film atau episode untuk diputar.")
                val streams = pluginManager.loadCloudStreamLinks(entry, content.providerName, playbackData)
                    .filter { it.url.isNotBlank() }
                val stream = streams.maxByOrNull { it.quality }
                    ?: throw IllegalStateException("Provider tidak menemukan link streaming yang dapat diputar.")
                val headers = stream.headers.toMutableMap()
                if (stream.referer.isNotBlank() && headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                    headers["Referer"] = stream.referer
                }
                // CloudStream providers expose different type labels; normalize the
                // declared type first, then fall back to the resolved URL extension.
                val streamType = stream.streamType.substringAfterLast('.').uppercase()
                val streamExtension = runCatching {
                    java.net.URI(stream.url).path.substringAfterLast('.', "").uppercase()
                }.getOrDefault("")
                val mimeType = when {
                    streamType in setOf("M3U8", "HLS") || streamType.contains("M3U8") || streamType.contains("HLS") || streamExtension == "M3U8" ->
                        "application/x-mpegURL"
                    streamType in setOf("DASH", "MPD") || streamType.contains("DASH") || streamExtension == "MPD" ->
                        "application/dash+xml"
                    streamType.contains("WEBM") || streamExtension == "WEBM" -> "video/webm"
                    streamType.contains("MKV") || streamType.contains("MATROSKA") || streamExtension == "MKV" ->
                        "video/x-matroska"
                    streamType.contains("MP4") || streamType.contains("VIDEO") || streamExtension == "MP4" -> "video/mp4"
                    else -> null
                }
                _playbackPreparationMessage.value = null
                player.playWithMimeType(
                    url = stream.url,
                    title = item.title,
                    startPositionMs = item.progressMs.coerceAtLeast(0L),
                    requestHeaders = headers,
                    mimeType = mimeType,
                    externalSubtitles = stream.subtitles,
                    videoInterceptor = stream.videoInterceptor,
                    pluginStreams = streams,
                    mediaCacheKey = item.sourceType + ":" + item.id
                )
                startPlaybackProgressPersistence(item)
                "Memutar ${item.title} melalui ${entry.name}."
                }
            }.onSuccess { message ->
                if (_currentlyPlaying.value?.id == item.id) showStatus(message)
            }.onFailure { error ->
                // Do not convert normal ViewModel cancellation into a playback error.
                if (error is kotlinx.coroutines.CancellationException &&
                    error !is kotlinx.coroutines.TimeoutCancellationException
                ) throw error
                // A slower provider result must never replace the state of a newer selection.
                if (_currentlyPlaying.value?.id == item.id) {
                    val detail = if (error is kotlinx.coroutines.TimeoutCancellationException) {
                        "provider tidak merespons dalam 45 detik"
                    } else {
                        error.localizedMessage ?: "sumber tidak tersedia"
                    }
                    val message = "CloudStream gagal memutar '${item.title}': $detail"
                    _playbackPreparationMessage.value = null
                    player.reportError(message)
                    showStatus(message)
                }
            }
        }
    }

    fun playCloudStreamTrailer(
        title: String,
        posterUrl: String?,
        stream: com.example.data.plugin.CloudStreamStream
    ) {
        val profileId = _activeProfile.value?.id ?: run {
            showStatus("Profil aktif tidak ditemukan.")
            return
        }
        if (stream.url.isBlank()) {
            showStatus("Link trailer tidak tersedia.")
            return
        }
        val headers = stream.headers.toMutableMap().apply {
            if (stream.referer.isNotBlank() && keys.none { it.equals("Referer", true) }) {
                put("Referer", stream.referer)
            }
        }
        val extension = runCatching {
            java.net.URI(stream.url).path.substringAfterLast('.', "").uppercase()
        }.getOrDefault("")
        val streamType = stream.streamType.substringAfterLast('.').uppercase()
        val mimeType = when {
            extension == "M3U8" || streamType.contains("HLS") -> "application/x-mpegURL"
            extension == "MPD" || streamType.contains("DASH") -> "application/dash+xml"
            extension == "WEBM" || streamType.contains("WEBM") -> "video/webm"
            extension == "MKV" || streamType.contains("MKV") -> "video/x-matroska"
            else -> "video/mp4"
        }
        val item = MediaItem(
            id = "external-stream:trailer:${UUID.randomUUID()}",
            profileId = profileId,
            title = "Trailer • ${title.ifBlank { "CloudStream" }}",
            url = stream.url,
            thumbnailUrl = posterUrl.orEmpty(),
            type = "VIDEO",
            sourceType = "CLOUDSTREAM_TRAILER",
            category = "CloudStream • Trailer",
            sourceUrl = stream.referer,
            createdAt = System.currentTimeMillis()
        )
        _currentlyPlaying.value = item
        _playbackPreparationMessage.value = null
        syncPlaybackQueue(item)
        player.playWithMimeType(
            url = stream.url,
            title = item.title,
            requestHeaders = headers,
            mimeType = mimeType,
            externalSubtitles = stream.subtitles,
            videoInterceptor = stream.videoInterceptor,
            pluginStreams = listOf(stream),
            mediaCacheKey = item.sourceType + ":" + item.id
        )
    }

    fun playDdtvMedia(item: MediaItem, streams: List<DdtvStream>) {
        val primary = streams.firstOrNull() ?: return
        // DDTV streams carry provider-specific authorization and may have no
        // recognizable file extension, so preserve headers and MIME explicitly.
        // Mirrors are handed to the player so a stale CDN host fails over
        // without another API round trip.
        val pluginStreams = streams.mapIndexed { index, stream ->
            CloudStreamStream(
                pluginName = "DDTV",
                providerName = "DDTV",
                name = if (index == 0) "Utama" else "Mirror ${index + 1}",
                source = "DDTV",
                url = stream.url,
                referer = "",
                headers = stream.headers,
                quality = streams.size - index,
                streamType = stream.manifestType
            )
        }
        syncPlaybackQueue(item)
        _playbackPreparationMessage.value = null
        _currentlyPlaying.value = item
        val streamExtension = runCatching {
            java.net.URI(primary.url).path.orEmpty().substringAfterLast('.', "").lowercase()
        }.getOrDefault("")
        val mimeType = when (primary.manifestType.lowercase()) {
            "hls", "m3u8" -> "application/x-mpegURL"
            "dash", "mpd" -> "application/dash+xml"
            "progressive", "mp4" -> when (streamExtension) {
                "m4v", "mp4" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "ts" -> "video/mp2t"
                "flv" -> "video/x-flv"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                else -> null
            }
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> null
        }
        player.playWithMimeType(
            url = normalizePlaybackUrl(primary.url),
            title = item.title,
            startPositionMs = item.progressMs,
            requestHeaders = primary.headers,
            mimeType = mimeType,
            pluginStreams = pluginStreams,
            mediaCacheKey = item.sourceType + ":" + item.id
        )
        startPlaybackProgressPersistence(item)
    }

    /**
     * Recover only the Telegram message currently needed by a visible media card.
     * No chat-history scan or video download is performed here.
     */
    /** Load the original Telegram photo only when it becomes the active TikTod item. */
    suspend fun loadTelegramPhotoFullResolution(item: MediaItem): String? {
        if (!item.sourceType.startsWith("TELEGRAM", true)) return null
        val fileId = item.extraInfo.split('&').firstOrNull { it.startsWith("fileId=") }
            ?.substringAfter('=')?.toIntOrNull()
            ?: item.url.substringAfterLast('/').substringBefore('.').toIntOrNull() ?: return null
        if (fileId <= 0) return null
        val context = getApplication<Application>().applicationContext
        val safeId = item.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(File(context.cacheDir, "telegram/full_photos"), "$safeId.img")
        val cached = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { target.takeIf { it.isFile && it.length() > 0L } }
        if (cached != null) return Uri.fromFile(cached).toString()
        val downloadedPath = kotlinx.coroutines.withTimeoutOrNull(90_000L) {
            kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                TelegramClientManager.downloadPhoto(fileId) { path -> if (continuation.isActive) continuation.resume(path) }
            }
        } ?: return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val source = File(downloadedPath)
            if (!source.isFile || source.length() <= 0L) {
                TelegramClientManager.deleteDownloadedFile(fileId)
                return@withContext null
            }
            runCatching { target.parentFile?.mkdirs(); source.copyTo(target, overwrite = true); Uri.fromFile(target).toString() }
                .getOrNull().also { TelegramClientManager.deleteDownloadedFile(fileId) }
        }
    }
    fun ensureTelegramMediaMetadata(item: MediaItem, resumePlayback: Boolean = false) {
        if (!item.sourceType.startsWith("TELEGRAM", true)) return

        val request = TelegramMetadataRecoveryRequest(resumePlayback)
        if (resumePlayback) _telegramPlaybackPreparationError.value = null
        val existing = telegramMetadataRecoveryInFlight.putIfAbsent(item.id, request)
        if (existing != null) {
            // Join the in-flight exact-message lookup. Promote it to playback work
            // rather than dropping the user's Play request behind a card refresh.
            if (resumePlayback) existing.promote()
            return
        }

        val identity = com.example.data.telegram.resolveTelegramMessageIdentity(
            itemId = item.id,
            extraInfo = item.extraInfo,
            mediaUrl = item.url,
            sourceUrl = item.sourceUrl
        )
        val chatId = identity?.chatId
        val messageId = identity?.messageId
        if (chatId == null || messageId == null) {
            telegramMetadataRecoveryInFlight.remove(item.id, request)
            if (request.resumePlayback.get()) {
                failTelegramPlaybackPreparation(item.id, "Identitas pesan Telegram tidak tersedia. Gunakan Coba Lagi untuk memulihkan sumber asal.")
            }
            return
        }

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var acquiredLane: Semaphore? = null
            var metadataResult: kotlinx.coroutines.CompletableDeferred<TelegramClientManager.MessageMediaLookup>? = null
            try {
                if (resumePlayback) {
                    // Playback gets its own permit, independent of catalogue enrichment.
                    telegramPlaybackMetadataSlots.acquire()
                    acquiredLane = telegramPlaybackMetadataSlots
                } else {
                    // Background catalogue enrichment is bounded and non-blocking.
                    if (telegramMetadataBackgroundSlots.tryAcquire()) {
                        acquiredLane = telegramMetadataBackgroundSlots
                    } else {
                        telegramMetadataRecoveryInFlight.remove(item.id, request)
                        if (request.resumePlayback.get()) ensureTelegramMediaMetadata(item, resumePlayback = true)
                        return@launch
                    }
                }

                val resultSignal = kotlinx.coroutines.CompletableDeferred<TelegramClientManager.MessageMediaLookup>()
                metadataResult = resultSignal
                // TDLib itself doesn't expose cancellation for GetMessage. On timeout we
                // cancel delivery, so a late response cannot mutate the local catalogue.
                TelegramClientManager.refreshMediaMessage(
                    chatId,
                    messageId,
                    shouldDeliver = { resultSignal.isActive }
                ) { lookup ->
                    resultSignal.complete(lookup)
                }

                // If Play is pressed while a background lookup is already running,
                // transfer its permit to the playback lane while reusing the same exact
                // GetMessage request. No duplicate TDLib request is sent.
                val timedResult = kotlinx.coroutines.withTimeoutOrNull(45_000L) {
                    val result = if (acquiredLane === telegramMetadataBackgroundSlots) {
                        kotlinx.coroutines.coroutineScope {
                            // A child waits for promotion while the parent waits for TDLib.
                            // Whichever finishes first wins; promotion transfers the permit.
                            val promotionJob = launch {
                                request.promoteToPlayback.await()
                                if (acquiredLane === telegramMetadataBackgroundSlots) {
                                    telegramMetadataBackgroundSlots.release()
                                    acquiredLane = null
                                    telegramPlaybackMetadataSlots.acquire()
                                    acquiredLane = telegramPlaybackMetadataSlots
                                }
                            }
                            try {
                                resultSignal.await()
                            } finally {
                                promotionJob.cancel()
                                promotionJob.join()
                            }
                        }
                    } else {
                        resultSignal.await()
                    }
                    Pair(true, result)
                }
                if (timedResult == null) {
                    resultSignal.cancel()
                    if (request.resumePlayback.get()) {
                        failTelegramPlaybackPreparation(
                            item.id,
                            "Telegram belum mengembalikan metadata setelah 45 detik. Sesi dan data lokal tetap dipertahankan; periksa koneksi lalu coba lagi."
                        )
                    }
                    return@launch
                }
                val lookup = timedResult.second
                val media = lookup.media
                if (media == null) {
                    if (request.resumePlayback.get()) {
                        val reason = when {
                            !lookup.failure.isNullOrBlank() -> "TDLib gagal membaca pesan asal: ${lookup.failure}"
                            lookup.confirmedUnavailable -> "Pesan asal tidak ditemukan atau sudah tidak dapat diakses oleh akun Telegram ini."
                            else -> "Pesan asal ditemukan, tetapi isinya bukan foto atau video yang didukung."
                        }
                        failTelegramPlaybackPreparation(item.id, "$reason Sesi dan data lokal tetap dipertahankan.")
                    }
                    return@launch
                }
                if (media.fileId <= 0) {
                    if (request.resumePlayback.get()) {
                        failTelegramPlaybackPreparation(item.id, "Identitas file Telegram tidak valid. Tekan Coba Lagi untuk mengulang pemulihan.")
                    }
                    return@launch
                }

                // Re-read the row before writing so a concurrent user rename or
                // other metadata edit is never overwritten by this recovery pass.
                val current = mediaDao.getMediaListForProfile(item.profileId)
                    .firstOrNull { it.id == item.id } ?: item
                val fields = current.extraInfo.split('&').mapNotNull { part ->
                    val separator = part.indexOf('=')
                    if (separator <= 0) null else part.substring(0, separator) to part.substring(separator + 1)
                }.toMap()
                var updated = current
                val legacyFilenameTitle = current.title.substringAfterLast('.').lowercase() in
                    setOf("mp4", "mkv", "webm", "mov", "avi", "m4v")
                val titleNeedsRecovery = current.title.isBlank() ||
                    current.title.equals("Video Telegram", true) ||
                    current.title.equals("Foto Telegram", true) ||
                    legacyFilenameTitle
                if (titleNeedsRecovery) {
                    val recoveredTitle = media.caption.lineSequence().firstOrNull()
                        ?.trim()?.takeIf { it.isNotBlank() }
                        ?: media.title.takeIf { it.isNotBlank() }
                    if (!recoveredTitle.isNullOrBlank()) updated = updated.copy(title = recoveredTitle.take(120))
                }

                val thumbnailFile = runCatching {
                    val uri = Uri.parse(current.thumbnailUrl)
                    if (uri.scheme == "file") uri.path?.let { File(it) } else null
                }.getOrNull()
                val thumbnailMissing = current.thumbnailUrl.isBlank() ||
                    (thumbnailFile != null && !thumbnailFile.isFile)
                val thumbnailId = fields["thumbnailFileId"]?.toIntOrNull()
                    ?.takeIf { it > 0 } ?: media.thumbnailFileId
                val refreshedExtension = resolveTelegramPlaybackFormat(media.mimeType).extension
                val refreshedStreamUrl = "telegram://media/${media.chatId}/${media.messageId}/${media.fileId}.$refreshedExtension"
                val extra = "chatId=${media.chatId}&messageId=${media.messageId}&fileId=${media.fileId}&mimeType=${media.mimeType}&thumbnailFileId=$thumbnailId"
                if (extra != updated.extraInfo || updated.url != refreshedStreamUrl) {
                    updated = updated.copy(url = refreshedStreamUrl, extraInfo = extra)
                }

                // Persist the exact message identity and start playback before any
                // optional thumbnail fetch. A late metadata result is UI-silent if
                // the user has already switched to another item.
                if (updated != current) runCatching { mediaDao.updateMedia(updated) }
                if (request.resumePlayback.get()) {
                    viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        if (_currentlyPlaying.value?.id == item.id) {
                            if (telegramPlaybackUrl(updated.url, updated.extraInfo) != null) {
                                _playbackPreparationMessage.value = null
                                _telegramPlaybackPreparationFailed.value = false
                                playMedia(updated, skipTelegramMetadataRefresh = true)
                            } else {
                                failTelegramPlaybackPreparation(
                                    item.id,
                                    "Metadata Telegram sudah diperiksa, tetapi alamat streaming belum lengkap. Tekan Coba Lagi untuk memulihkan sumber."
                                )
                            }
                        }
                    }
                }
                if (thumbnailMissing && thumbnailId > 0 && !request.resumePlayback.get()) {
                    val downloaded = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                        kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                            TelegramClientManager.downloadThumbnail(thumbnailId) { path ->
                                if (continuation.isActive) continuation.resume(path)
                            }
                        }
                    }
                    val source = downloaded?.let { File(it) }
                    if (source != null && source.isFile && source.length() > 0L) {
                        val directory = File(getApplication<Application>().cacheDir, "telegram/thumbnails")
                            .apply { mkdirs() }
                        val target = File(directory, "${current.id}.jpg")
                        runCatching {
                            source.copyTo(target, overwrite = true)
                            TelegramClientManager.deleteDownloadedFile(thumbnailId)
                            updated = updated.copy(thumbnailUrl = Uri.fromFile(target).toString())
                            runCatching { mediaDao.updateMedia(updated) }
                        }
                    }
                }

                // Also handle a Play tap that promotes this request after metadata
                // resolution has already passed the first playback decision point.
                if (request.resumePlayback.get() &&
                    _currentlyPlaying.value?.id == item.id &&
                    telegramPlaybackUrl(updated.url, updated.extraInfo) != null
                ) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        if (_currentlyPlaying.value?.id == item.id &&
                            _playbackPreparationMessage.value != null
                        ) {
                            _playbackPreparationMessage.value = null
                            _telegramPlaybackPreparationFailed.value = false
                            playMedia(updated, skipTelegramMetadataRefresh = true)
                        }
                    }
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.w("NSiO.TelegramMetadata", "Metadata recovery failed for ${item.id}", error)
                if (request.resumePlayback.get()) {
                    failTelegramPlaybackPreparation(
                        item.id,
                        "Pemulihan metadata Telegram gagal: ${error.localizedMessage ?: error.javaClass.simpleName}. Tekan Coba Lagi."
                    )
                }
            } finally {
                // Also suppress late TDLib callbacks if this ViewModel job is cancelled
                // while waiting for a priority permit or during application shutdown.
                metadataResult?.cancel()
                acquiredLane?.release()
                telegramMetadataRecoveryInFlight.remove(item.id, request)
            }
        }
    }

    /**
     * Refresh only the Telegram playlist that owns the failed item, then retry playback.
     * A unique title/caption match may recover a canonical row when an older row lost its message ID.
     */
    fun refreshTelegramSourceAndResume(item: MediaItem) {
        if (!item.sourceType.startsWith("TELEGRAM", true)) return
        // The Telegram session is global, but its playlist remains owned by the item's profile.
        val profileId = item.profileId.ifBlank { _activeProfile.value?.id.orEmpty() }
        if (profileId.isBlank()) {
            showStatus("Profil NSiO belum siap. Coba lagi setelah profil dimuat.")
            return
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    player.clearError()
                    player.stop()
                    _currentlyPlaying.value = item
                    _playbackPreparationMessage.value = "Memulihkan sumber dan identitas pesan Telegram..."
                    _telegramPlaybackPreparationFailed.value = false
                    _telegramPlaybackPreparationError.value = null
                }
                val identity = com.example.data.telegram.resolveTelegramMessageIdentity(
                    itemId = item.id, extraInfo = item.extraInfo, mediaUrl = item.url, sourceUrl = item.sourceUrl
                )
                val playlists = sourcePlaylistDao.getForProfile(profileId)
                    .filter { it.sourceType.startsWith("TELEGRAM", true) }
                fun SourcePlaylist.chatIdOrNull(): Long? =
                    url.trim().removePrefix("telegram://chat/").substringBefore('/').substringBefore('?').toLongOrNull()
                // If the exact message identity is available, refresh only that message
                // first. TDLib supplies the current fileId; the recovery routine persists it
                // before playback is retried, avoiding stale but well-formed local file IDs.
                if (identity != null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        showStatus("Memeriksa ulang metadata pesan Telegram sebelum memutar…")
                        ensureTelegramMediaMetadata(item, resumePlayback = true)
                    }
                    return@launch
                }
                val playlistById = playlists.singleOrNull { it.id == item.playlistId }
                val identityMatches = identity?.let { message ->
                    playlists.filter { it.chatIdOrNull() == message.chatId }
                }.orEmpty()
                val sourceChatId = item.sourceUrl.trim()
                    .removePrefix("telegram://chat/").substringBefore('/').substringBefore('?').toLongOrNull()
                val sourceMatches = sourceChatId?.let { chatId ->
                    playlists.filter { it.chatIdOrNull() == chatId }
                }.orEmpty()
                // Never pick the first of multiple playlists that point to the same chat.
                val playlist = playlistById
                    ?: identityMatches.singleOrNull()
                    ?: sourceMatches.singleOrNull()
                if (playlist == null) {
                    failTelegramPlaybackPreparation(item.id, "Playlist asal video tidak ditemukan. Data lokal tetap dipertahankan.")
                    return@launch
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    showStatus("Menyinkronkan sumber Telegram ${playlist.name}…")
                }
                // A zero count is valid when no new media exists, so verify the
                // sync lifecycle and completion state instead of interpreting the count.
                TelegramCatalogSync.run(getApplication<Application>(), database, profileId, playlist.id)
                val syncState = TelegramClientManager.state.value
                val syncProgress = TelegramCatalogSync.progress.value
                if (syncState.stage != TelegramClientManager.AuthStage.READY ||
                    syncProgress.running ||
                    syncProgress.totalSources != 1 ||
                    syncProgress.completedSources != syncProgress.totalSources ||
                    !syncProgress.status.startsWith("Refresh selesai")
                ) {
                    val reason = when {
                        syncState.stage != TelegramClientManager.AuthStage.READY ->
                            "Sesi Telegram belum siap (${syncState.stage})."
                        syncProgress.totalSources == 0 ->
                            "Playlist tidak ikut diproses oleh sinkronisasi."
                        else -> syncProgress.status.ifBlank { "Status sinkronisasi belum dapat dipastikan." }
                    }
                    failTelegramPlaybackPreparation(item.id, "$reason Pemutaran tidak diulang menggunakan data lama.")
                    return@launch
                }
                val rows = mediaDao.getMediaListForProfile(profileId)
                    .filter { it.playlistId == playlist.id && it.sourceType.startsWith("TELEGRAM", true) }
                val exact = rows.firstOrNull { it.id == item.id }
                val normalizedTitle = item.title.trim().lowercase()
                val normalizedCaption = item.caption.trim().lowercase()
                val titleMatches = if (normalizedTitle.isBlank() || normalizedTitle in setOf("video telegram", "foto telegram")) {
                    emptyList()
                } else rows.filter {
                    it.title.trim().lowercase() == normalizedTitle ||
                        (normalizedCaption.isNotBlank() && it.caption.trim().lowercase() == normalizedCaption)
                }
                val recovered = exact?.takeIf { telegramPlaybackUrl(it.url, it.extraInfo) != null }
                    ?: titleMatches.singleOrNull()?.takeIf { telegramPlaybackUrl(it.url, it.extraInfo) != null }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    // A playlist refresh can finish after the user has switched videos.
                    if (_currentlyPlaying.value?.id != item.id) return@withContext
                    if (recovered != null) {
                        _playbackPreparationMessage.value = null
                        _telegramPlaybackPreparationFailed.value = false
                        playMedia(recovered, skipTelegramMetadataRefresh = true)
                        showStatus("Identitas video berhasil dipulihkan. Melanjutkan pemutaran.")
                    } else {
                        failTelegramPlaybackPreparation(item.id, "Sinkronisasi selesai, tetapi pesan asal video belum dapat dipastikan. Video lain dengan judul serupa tidak akan dipilih otomatis.")
                    }
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("NSiO.TelegramPlayback", "Refresh source before playback failed for ${item.id}", error)
                failTelegramPlaybackPreparation(item.id, "Sinkronisasi Telegram gagal: ${error.localizedMessage ?: error.javaClass.simpleName}. Data lama tetap dipertahankan.")
            }
        }
    }

    fun playMedia(item: MediaItem, skipTelegramMetadataRefresh: Boolean = false) {
        if (item.sourceType.startsWith("TELEGRAM", true) && !_isTelegramUnlocked.value) {
            showStatus("Playlist Telegram terkunci. Buka Daftar Playlist dan verifikasi PIN NSiO terlebih dahulu.")
            return
        }
        if (item.sourceType.startsWith("TELEGRAM", true) && !skipTelegramMetadataRefresh) {
            // Fast path: identity already valid -> play immediately and reuse Telegram cache bytes.
            // This avoids "reload/download again" feeling when swiping back to a watched TikTod item.
            val hasValidTelegramIdentity = telegramPlaybackUrl(item.url, item.extraInfo) != null
            if (!hasValidTelegramIdentity) {
                syncPlaybackQueue(item)
                player.clearError()
                player.stop()
                _currentlyPlaying.value = item
                _playbackPreparationMessage.value = "Memeriksa identitas pesan dan menyiapkan sumber Telegram..."
                _telegramPlaybackPreparationFailed.value = false
                _telegramPlaybackPreparationError.value = null
                ensureTelegramMediaMetadata(item, resumePlayback = true)
                return
            }
            // Identity valid: skip blocking metadata refresh so cached playback starts instantly.
        }
        _telegramPlaybackPreparationFailed.value = false
        syncPlaybackQueue(item)
        if (item.sourceType == "CLOUDSTREAM") {
            player.clearError()
            player.stop()
            _playbackPreparationMessage.value = "Mencari sumber video dari plugin..."
            _currentlyPlaying.value = item
            playCloudStreamMedia(item)
            return
        }
        val useNativePlayer = shouldUseNativePlayer(item.type, item.url)
        if (!useNativePlayer) player.stop()
        _playbackPreparationMessage.value = null
        _currentlyPlaying.value = item
        if (useNativePlayer) {
            val headers = item.extraInfo.split('&')
                .mapNotNull { entry ->
                    val separator = entry.indexOf('=')
                    if (separator <= 0) null else entry.substring(0, separator).trim() to entry.substring(separator + 1).trim()
                }
                .filter { it.first.isNotBlank() && it.second.isNotBlank() }
                .toMap()
                .toMutableMap()
            if (item.sourceUrl.startsWith("http", ignoreCase = true)) {
                headers.putIfAbsent("Referer", item.sourceUrl)
                runCatching {
                    val source = java.net.URI(item.sourceUrl)
                    if (!headers.containsKey("Origin") && !source.host.isNullOrBlank()) {
                        headers["Origin"] = "${source.scheme}://${source.host}${if (source.port > 0) ":${source.port}" else ""}"
                    }
                }
            }
            if (item.sourceType.startsWith("TELEGRAM", ignoreCase = true)) {
                // Telegram rows must never fall through to HTTP: legacy HTTPS stream URLs
                // can be expired and return 403 even while the TDLib session is valid.
                val declaredMimeType = headers.remove("mimeType")
                headers.remove("chatId")
                headers.remove("messageId")
                headers.remove("fileId")
                headers.remove("thumbnailFileId")
                val telegramUrl = telegramPlaybackUrl(item.url, item.extraInfo)
                if (telegramUrl == null) {
                    showStatus("Metadata Telegram belum lengkap. NSiO sedang memulihkan identitas pesan dan akan melanjutkan pemutaran otomatis jika berhasil.")
                    ensureTelegramMediaMetadata(item, resumePlayback = true)
                    return
                }
                val mimeType = telegramPlaybackMimeType(declaredMimeType, telegramUrl)
                player.playWithMimeType(
                    url = telegramUrl,
                    title = item.title,
                    startPositionMs = item.progressMs,
                    requestHeaders = headers,
                    mimeType = mimeType,
                    mediaCacheKey = "${item.sourceType}:${item.id}"
                )
            } else {
                player.play(normalizePlaybackUrl(item.url), item.title, item.progressMs, headers, "${item.sourceType}:${item.id}")
            }
            startPlaybackProgressPersistence(item)
        } else {
            player.clearError()
        }
    }

    /**
     * Pause native playback and persist its last position when the host activity
     * loses the foreground. Playback intentionally does not auto-resume on return.
     */
    fun pausePlaybackForBackground() {
        val current = _currentlyPlaying.value ?: return
        val isNativeVideo = shouldUseNativePlayer(current.type, current.url)
        if (!isNativeVideo) return

        player.pause()
        val positionMs = player.playerState.value.currentPositionMs.coerceAtLeast(0L)
        persistPlaybackProgress(current, positionMs, player.playerState.value.durationMs)
        playbackPersistenceJob?.cancel()
    }

    private fun startPlaybackProgressPersistence(item: MediaItem) {
        playbackPersistenceJob?.cancel()
        if (item.id.startsWith("external-stream:")) return
        playbackPersistenceJob = viewModelScope.launch {
            while (isActive && _currentlyPlaying.value?.id == item.id) {
                delay(5_000)
                if (_currentlyPlaying.value?.id != item.id) break
                val state = player.playerState.value
                if (state.isPlaying && state.currentPositionMs > 0L) {
                    val duration = state.durationMs.coerceAtLeast(item.durationMs)
                    runCatching {
                        mediaDao.updatePlaybackState(
                            item.id,
                            state.currentPositionMs.coerceAtLeast(0L),
                            duration,
                            System.currentTimeMillis()
                        )
                    }
                }
            }
        }
    }

    /** Stores duration learned by a silent TikTod preview without changing watch progress/history. */
    fun savePreviewMediaDuration(mediaId: String, durationMs: Long) {
        if (mediaId.isBlank() || durationMs <= 0L || mediaId.startsWith("external-stream:")) return
        viewModelScope.launch {
            runCatching { mediaDao.updateDurationIfMissing(mediaId, durationMs) }
        }
    }

    private fun persistPlaybackProgress(item: MediaItem, positionMs: Long, durationMs: Long) {
        // External streams have no catalog row; CloudStream catalog items do.
        if (item.id.startsWith("external-stream:")) return
        val safePosition = positionMs.coerceAtLeast(0L)
        viewModelScope.launch {
            runCatching { mediaDao.updatePlaybackState(item.id, safePosition, durationMs.coerceAtLeast(item.durationMs)) }
            authManager.currentUser?.let { user ->
                runCatching {
                    cloudRepository.saveMediaItem(user.uid, item.copy(
                        progressMs = safePosition,
                        durationMs = durationMs.coerceAtLeast(item.durationMs),
                        lastWatchedAt = if (safePosition > 0L) System.currentTimeMillis() else item.lastWatchedAt
                    ))
                }
            }
        }
    }

    fun closePlayer() {
        val current = _currentlyPlaying.value
        val isPlayableVideo = current?.let { shouldUseNativePlayer(it.type, it.url) } == true
        if (current != null && isPlayableVideo) {
            val pos = player.playerState.value.currentPositionMs.coerceAtLeast(0L)
            persistPlaybackProgress(current, pos, player.playerState.value.durationMs)
        }
        playbackPersistenceJob?.cancel()
        player.stop()
        _currentlyPlaying.value = null
    }

    // --- Download ---
    fun downloadMedia(item: MediaItem) {
        if (item.sourceType.startsWith("TELEGRAM", true) && !_isTelegramUnlocked.value) {
            showStatus("Unduhan Telegram terkunci. Verifikasi PIN NSiO terlebih dahulu.")
            return
        }
        viewModelScope.launch {
            try {
                if (item.sourceType.equals("TELEGRAM", true)) {
                    val fields = item.extraInfo.split('&').mapNotNull { part ->
                        val separator = part.indexOf('=')
                        if (separator <= 0) null else part.substring(0, separator) to part.substring(separator + 1)
                    }.toMap()
                    val chatId = fields["chatId"]?.toLongOrNull() ?: throw IllegalArgumentException("ID chat Telegram tidak valid.")
                    val messageId = fields["messageId"]?.toLongOrNull() ?: throw IllegalArgumentException("ID pesan Telegram tidak valid.")
                    val fileId = fields["fileId"]?.toIntOrNull() ?: throw IllegalArgumentException("ID file Telegram tidak valid.")
                    val media = TelegramClientManager.TelegramMedia(
                        chatId = chatId,
                        messageId = messageId,
                        title = item.title,
                        fileId = fileId,
                        isPhoto = item.type.equals("PHOTO", true),
                        mimeType = fields["mimeType"].orEmpty().ifBlank { if (item.type.equals("PHOTO", true)) "image/jpeg" else "" },
                        caption = item.caption,
                        createdAt = item.createdAt
                    )
                    val downloaded = kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                        TelegramClientManager.downloadMedia(media) { path ->
                            if (continuation.isActive) continuation.resume(path)
                        }
                    } ?: throw IllegalStateException("Telegram gagal mengunduh file.")
                    val extension = if (item.type.equals("PHOTO", true)) {
                        "jpg"
                    } else {
                        resolveTelegramPlaybackFormat(fields["mimeType"]).extension
                    }
                    downloadManager.importCompletedDownload(item.id, item.title, File(downloaded), extension)
                    TelegramClientManager.deleteDownloadedFile(fileId)
                    showStatus("Unduhan '${item.title}' selesai dan tersimpan.")
                    return@launch
                }
                val headers = item.extraInfo.split('&')
                    .mapNotNull { entry ->
                        val separator = entry.indexOf('=')
                        if (separator <= 0) null else entry.substring(0, separator).trim() to entry.substring(separator + 1).trim()
                    }
                    .filter { it.first.isNotBlank() && it.second.isNotBlank() }
                    .toMap()
                    .toMutableMap()
                if (item.sourceUrl.startsWith("http", ignoreCase = true)) {
                    headers.putIfAbsent("Referer", item.sourceUrl)
                    runCatching {
                        val source = java.net.URI(item.sourceUrl)
                        if (!headers.containsKey("Origin") && !source.host.isNullOrBlank()) {
                            headers["Origin"] = "${source.scheme}://${source.host}${if (source.port > 0) ":${source.port}" else ""}"
                        }
                    }
                }
                downloadManager.enqueueDownload(item.id, item.title, item.url, headers)
                showStatus("Unduhan '${item.title}' dimulai")
            } catch (e: Exception) {
                showStatus("Gagal memulai unduhan: ${e.localizedMessage ?: "URL tidak didukung"}")
            }
        }
    }

    fun pauseDownload(id: String) {
        viewModelScope.launch { runCatching { downloadManager.pauseDownload(id) }.onFailure { showStatus("Gagal menjeda unduhan: ${it.localizedMessage}") } }
    }

    fun resumeDownload(id: String) {
        viewModelScope.launch { runCatching { downloadManager.resumeDownload(id) }.onFailure { showStatus("Gagal melanjutkan unduhan: ${it.localizedMessage}") } }
    }

    fun retryDownload(id: String) {
        viewModelScope.launch { runCatching { downloadManager.retryDownload(id) }.onFailure { showStatus("Gagal mengulang unduhan: ${it.localizedMessage}") } }
    }

    fun cancelDownload(id: String) {
        viewModelScope.launch { runCatching { downloadManager.cancelDownload(id) }.onFailure { showStatus("Gagal menghapus unduhan: ${it.localizedMessage}") } }
    }

    // --- Backup & Restore ---
    fun runProfileBackup(onResult: (BackupResult) -> Unit) {
        val p = _activeProfile.value ?: return
        val s = _settings.value
        val items = _mediaList.value
        val playlists = _sourcePlaylists.value
        val pin = if (p.isPinEnabled) PinVault.decrypt(getApplication(), p.pin) else ""
        val avatarAssignments = TikTodLocalStore(getApplication()).avatarAssignments(p.id)
        viewModelScope.launch {
            val res = BackupUtils.createProfileBackup(
                context = getApplication(),
                profile = p,
                settings = s,
                mediaList = items,
                sourcePlaylists = playlists,
                profilePin = pin,
                avatarAssignments = avatarAssignments
            )
            showStatus(res.message)
            onResult(res)
        }
    }

    fun runFullBackupAman(onResult: (BackupResult) -> Unit) {
        viewModelScope.launch {
            val res = BackupUtils.createFullBackup(getApplication(), database)
            showStatus(res.message)
            onResult(res)
        }
    }

    fun restoreBackupAsNewProfile(jsonContent: String, backupPin: String = "", onResult: (BackupResult) -> Unit) {
        viewModelScope.launch {
            val result = BackupUtils.restoreAsNewProfile(getApplication(), database, jsonContent, backupPin)
            if (result.isSuccess) {
                _profiles.value = profileDao.getAllProfilesList().map {
                    it.copy(pin = PinVault.decrypt(getApplication(), it.pin))
                }
            }
            showStatus(result.message)
            onResult(result)
        }
    }

    fun restoreBackupToExistingProfile(jsonContent: String, recipientProfileId: String, backupPin: String = "", onResult: (BackupResult) -> Unit) {
        viewModelScope.launch {
            val recipient = profileDao.getProfileById(recipientProfileId)
            if (recipient == null) {
                val result = BackupResult(false, message = "Profil penerima tidak ditemukan.")
                showStatus(result.message)
                onResult(result)
                return@launch
            }
            val result = BackupUtils.restoreFromFile(getApplication(), database, jsonContent, recipientProfileId, backupPin)
            if (result.isSuccess) {
                _profiles.value = profileDao.getAllProfilesList().map { stored ->
                    stored.copy(pin = PinVault.decrypt(getApplication(), stored.pin))
                }
            }
            showStatus(result.message)
            onResult(result)
        }
    }
    fun restoreBackup(jsonContent: String, backupPin: String = "", onResult: (BackupResult) -> Unit) {
        val recipientProfileId = _activeProfile.value?.id.orEmpty()
        viewModelScope.launch {
            val res = BackupUtils.restoreFromFile(
                getApplication(), database, jsonContent, recipientProfileId, backupPin
            )
            // Profile backups are additive imports into the active profile. Do not reload
            // startup state here because that would reset the active profile to the default.
            if (runCatching {
                    org.json.JSONObject(BackupAmanManager.extractJson(jsonContent)).optString("backupType") == "FULL_BACKUP_AMAN"
                }.getOrDefault(false)) {
                loadInitialData()
            }
            if (res.isSuccess && recipientProfileId.isNotBlank()) {
                val refreshedProfiles = profileDao.getAllProfilesList().map { stored ->
                    stored.copy(pin = PinVault.decrypt(getApplication(), stored.pin))
                }
                _profiles.value = refreshedProfiles
                _activeProfile.value = refreshedProfiles.firstOrNull { it.id == recipientProfileId }
            }
            showStatus(res.message)
            onResult(res)
        }
    }

    fun showStatus(msg: String) {
        _statusMessage.value = msg
    }

    fun clearStatus() {
        _statusMessage.value = null
    }

    override fun onCleared() {
        if (TelegramClientManager.onNewMediaMessage === telegramNewMediaListener) TelegramClientManager.onNewMediaMessage = null
        telegramNewMessageSyncJobs.values.forEach { it.cancel() }
        telegramNewMessageSyncJobs.clear()
        super.onCleared()
        // Playback engine is application-scoped and is released by process teardown,
        // not by an Activity/ViewModel leaving the foreground.
    }
}
