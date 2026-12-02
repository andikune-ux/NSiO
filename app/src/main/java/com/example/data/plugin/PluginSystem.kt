package com.example.data.plugin

import android.content.Context
import android.content.SharedPreferences
import com.example.data.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class PluginManifest(
    val name: String,
    val pluginClassName: String,
    val version: Int,
    val description: String,
    val url: String = "",
    val author: String = "NSiO Community",
    val iconUrl: String = ""
)

data class CloudStreamPluginEntry(
    val name: String,
    val internalName: String,
    val version: Int,
    val apiVersion: Int,
    val status: Int,
    val url: String,
    val description: String,
    val authors: List<String>,
    val tvTypes: List<String>,
    val language: String,
    val iconUrl: String,
    val fileHash: String,
    val fileSize: Long
)

data class RepoManifest(
    val name: String,
    val description: String,
    val manifestVersion: Int = 1,
    val pluginLists: List<String> = emptyList(),
    val sourceUrl: String = "",
    val plugins: List<CloudStreamPluginEntry> = emptyList(),
    val isBuiltIn: Boolean = false
)

data class InstalledCloudStreamPlugin(
    val entry: CloudStreamPluginEntry,
    val repositoryName: String,
    val pluginId: String,
    val installedVersion: Int,
    val repositorySource: String = ""
) {
    val updateAvailable: Boolean get() = entry.version > installedVersion
}

data class RepositoryRefreshOutcome(
    val repositoryName: String,
    val sourceUrl: String,
    val success: Boolean,
    val pluginCount: Int,
    val error: String? = null
)

data class RepositoryRefreshSummary(
    val repositoriesRefreshed: Int,
    val repositoryFailures: Int,
    val pluginsUpdated: Int,
    val pluginUpdateFailures: Int,
    val outcomes: List<RepositoryRefreshOutcome>,
    val completedAt: Long
) {
    val message: String
        get() = buildString {
            append(repositoriesRefreshed)
            append(" repo diperbarui")
            if (repositoryFailures > 0) append(" • $repositoryFailures gagal")
            if (pluginsUpdated > 0) append(" • $pluginsUpdated plugin diperbarui")
            if (pluginUpdateFailures > 0) append(" • $pluginUpdateFailures plugin gagal")
        }
}

abstract class BasePlugin {
    open var filename: String = ""
    open var manifest: PluginManifest? = null
    open var isLoaded: Boolean = false
    abstract fun load(context: Context)
    abstract fun beforeUnload()
}

open class Plugin : BasePlugin() {
    var openSettings: (() -> Unit)? = null
    var onVideoClick: ((MediaItem) -> Unit)? = null
    override fun load(context: Context) { isLoaded = true }
    override fun beforeUnload() { isLoaded = false }
    open fun registerVideoClickAction(action: (MediaItem) -> Unit) { onVideoClick = action }
    open suspend fun searchMedia(query: String): List<MediaItem> = emptyList()
}

class PluginManager private constructor(appContext: Context) {
    private val context: Context = appContext.applicationContext
    private val prefs: SharedPreferences = this.context.getSharedPreferences("nsio_plugins_prefs", Context.MODE_PRIVATE)

    private val cloudStreamRuntime = CloudStreamPluginRuntime(this.context)
    companion object {
        private const val NSFW_CATALOG_ENABLED_KEY = "nsfw_catalog_enabled"
        private const val MAX_CLOUDSTREAM_ARTIFACT_BYTES = 128L * 1024L * 1024L
        private const val KEY_LAST_REPOSITORY_REFRESH_AT = "last_repository_refresh_at"
        private const val KEY_LAST_REPOSITORY_REFRESH_MESSAGE = "last_repository_refresh_message"
        private const val KEY_REPOSITORY_SOURCE_PREFIX = "cloudstream_repo_source_"
        private const val KEY_INSTALLED_VERSION_PREFIX = "cloudstream_installed_version_"
        private const val REMOTE_REPOSITORY_CATALOG_URL =
            "https://raw.githubusercontent.com/andikune-ux/NSiO/main/config/repository_catalog.json"
        private const val BUNDLED_REPOSITORY_CATALOG_ASSET = "repository_catalog.json"
        private const val DEFAULT_REFRESH_MAX_AGE_MILLIS = 60L * 60L * 1000L
        private const val MAX_JSON_BYTES = 8L * 1024L * 1024L
        private const val MAX_CATALOG_BYTES = 512L * 1024L
        const val PLUGINS_KEY = "installed_online_plugins"
        const val PLUGINS_KEY_LOCAL = "installed_local_plugins"
        const val REPOSITORIES_KEY = "extension_repositories"

        @Volatile
        private var instance: PluginManager? = null

        fun getInstance(context: Context): PluginManager =
            instance ?: synchronized(this) {
                instance ?: PluginManager(context.applicationContext).also { instance = it }
            }
    }
    fun isNsfwCatalogEnabled(): Boolean = prefs.getBoolean(NSFW_CATALOG_ENABLED_KEY, false)

    fun setNsfwCatalogEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(NSFW_CATALOG_ENABLED_KEY, enabled).apply()
    }

    private val _installedPlugins = MutableStateFlow<List<Plugin>>(emptyList())
    val installedPlugins: StateFlow<List<Plugin>> = _installedPlugins.asStateFlow()
    private val _repositories = MutableStateFlow<List<RepoManifest>>(emptyList())
    val repositories: StateFlow<List<RepoManifest>> = _repositories.asStateFlow()
    private val _installedCloudStreamVersions = MutableStateFlow<Map<String, Set<Int>>>(emptyMap())
    val installedCloudStreamVersions: StateFlow<Map<String, Set<Int>>> = _installedCloudStreamVersions.asStateFlow()
    private val _isRefreshingRepositoryCatalog = MutableStateFlow(false)
    val isRefreshingRepositoryCatalog: StateFlow<Boolean> = _isRefreshingRepositoryCatalog.asStateFlow()
    private val _lastRepositoryRefreshAt = MutableStateFlow(prefs.getLong(KEY_LAST_REPOSITORY_REFRESH_AT, 0L))
    val lastRepositoryRefreshAt: StateFlow<Long> = _lastRepositoryRefreshAt.asStateFlow()
    private val _repositoryRefreshMessage = MutableStateFlow(
        prefs.getString(KEY_LAST_REPOSITORY_REFRESH_MESSAGE, null)
    )
    val repositoryRefreshMessage: StateFlow<String?> = _repositoryRefreshMessage.asStateFlow()
    private val _repositoryRefreshOutcomes = MutableStateFlow<List<RepositoryRefreshOutcome>>(emptyList())
    val repositoryRefreshOutcomes: StateFlow<List<RepositoryRefreshOutcome>> = _repositoryRefreshOutcomes.asStateFlow()
    private val refreshMutex = Mutex()
    private val repositoryWriteLock = Any()

    private data class DetailedRepositoryRefresh(
        val refreshed: Int,
        val failures: Int,
        val outcomes: List<RepositoryRefreshOutcome>
    )

    private data class RepositoryFetchResult(
        val repository: RepoManifest,
        val updated: RepoManifest?,
        val error: String?
    )

    init {
        refreshInstalledCloudStreamIndex()
        loadRepositories()
        loadInstalledPlugins()
    }

    /**
     * Stable source keys used to associate imported catalog records with their
     * CloudStream provider and the repository that distributes it.
     */
    fun cloudStreamPluginId(entry: CloudStreamPluginEntry): String {
        val internalName = entry.internalName.trim().lowercase().ifBlank { entry.name.trim().lowercase() }
        val repositoryId = cloudStreamRepositoryId(entry)
        return if (repositoryId.isBlank()) internalName else "$repositoryId:$internalName"
    }

    fun cloudStreamRepositoryId(entry: CloudStreamPluginEntry): String {
        val repository = _repositories.value.firstOrNull { repo ->
            repo.plugins.any { installed ->
                installed.internalName.equals(entry.internalName, ignoreCase = true) &&
                    installed.url == entry.url
            }
        } ?: return ""
        val rawSource = repository.sourceUrl.ifBlank { repository.pluginLists.firstOrNull().orEmpty() }.trim()
        if (rawSource.isBlank()) return ""
        val source = runCatching {
            val uri = URI(rawSource).normalize()
            URI(
                uri.scheme?.lowercase(),
                uri.userInfo,
                uri.host?.lowercase(),
                uri.port,
                uri.path,
                uri.query,
                uri.fragment
            ).toASCIIString()
        }.getOrDefault(rawSource)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun cloudStreamRepositoryName(entry: CloudStreamPluginEntry): String =
        _repositories.value.firstOrNull { repo ->
            repo.plugins.any { installed ->
                installed.internalName.equals(entry.internalName, ignoreCase = true) &&
                    installed.url == entry.url
            }
        }?.name.orEmpty()

    private fun cloudStreamRepositorySource(entry: CloudStreamPluginEntry): String =
        _repositories.value.firstOrNull { repo ->
            repo.plugins.any { installed ->
                installed.internalName.equals(entry.internalName, ignoreCase = true) &&
                    installed.url == entry.url
            }
        }?.sourceUrl?.ifBlank { _repositories.value.firstOrNull { it.plugins.any { p -> p.url == entry.url } }?.pluginLists?.firstOrNull().orEmpty() }.orEmpty()

    fun findCloudStreamPlugin(pluginId: String): CloudStreamPluginEntry? {
        if (pluginId.isBlank()) return null
        val entries = _repositories.value.asSequence()
            .flatMap { it.plugins.asSequence() }
            .filter { entry ->
                entry.status != 0 && hasInstalledCloudStreamPlugin(entry)
            }
        val exact = entries.firstOrNull { cloudStreamPluginId(it) == pluginId }
        if (exact != null) return exact
        // A repository may move to a new host or manifest URL, which changes the
        // stable plugin ID stored with older catalogue rows. Fall back to the
        // internal plugin name when the exact repository-scoped ID is gone.
        val legacyInternalName = pluginId.substringAfterLast(':').trim()
        if (legacyInternalName.isBlank()) return null
        return _repositories.value.asSequence()
            .flatMap { it.plugins.asSequence() }
            .firstOrNull { entry ->
                entry.status != 0 && hasInstalledCloudStreamPlugin(entry) &&
                    entry.internalName.trim().equals(legacyInternalName, ignoreCase = true)
            }
    }

    private fun safePluginName(entry: CloudStreamPluginEntry): String =
        entry.internalName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    private fun repositorySourceKey(safeName: String): String = "$KEY_REPOSITORY_SOURCE_PREFIX$safeName"

    private fun installedVersionKey(safeName: String): String = "$KEY_INSTALLED_VERSION_PREFIX$safeName"

    private fun refreshInstalledCloudStreamIndex() {
        val root = File(context.filesDir, "cloudstream_plugins")
        val versions = mutableMapOf<String, MutableSet<Int>>()
        root.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.endsWith(".cs3", ignoreCase = true) || file.length() <= 0L) {
                return@forEach
            }
            val stem = file.nameWithoutExtension
            val version = stem.substringAfterLast('-', "").toIntOrNull() ?: return@forEach
            val safeName = stem.substringBeforeLast('-')
            if (safeName.isNotBlank()) versions.getOrPut(safeName) { mutableSetOf() }.add(version)
        }
        _installedCloudStreamVersions.value = versions.mapValues { it.value.toSet() }
    }

    fun installedCloudStreamVersion(entry: CloudStreamPluginEntry): Int? =
        _installedCloudStreamVersions.value[safePluginName(entry)]?.maxOrNull()

    fun hasInstalledCloudStreamPlugin(entry: CloudStreamPluginEntry): Boolean =
        !_installedCloudStreamVersions.value[safePluginName(entry)].isNullOrEmpty()

    /**
     * Installed plugins shown in the management screen. When the same plugin exists in
     * several repositories, the repository that originally supplied the artifact wins.
     */
    fun installedCloudStreamEntries(): List<InstalledCloudStreamPlugin> {
        val versions = _installedCloudStreamVersions.value
        if (versions.isEmpty()) return emptyList()
        return _repositories.value
            .flatMap { repository ->
                val source = repository.sourceUrl.ifBlank { repository.pluginLists.firstOrNull().orEmpty() }
                repository.plugins.map { entry -> Triple(repository, entry, source) }
            }
            .mapNotNull { (repository, entry, source) ->
                if (entry.status == 0) return@mapNotNull null
                val safeName = safePluginName(entry)
                val installedVersion = versions[safeName]?.maxOrNull() ?: return@mapNotNull null
                InstalledCloudStreamPlugin(
                    entry = entry,
                    repositoryName = repository.name,
                    pluginId = cloudStreamPluginId(entry),
                    installedVersion = installedVersion,
                    repositorySource = source
                )
            }
            .groupBy { safePluginName(it.entry) }
            .mapNotNull { (safeName, candidates) ->
                val remembered = prefs.getString(repositorySourceKey(safeName), null)
                candidates.firstOrNull { remembered != null && it.repositorySource == remembered }
                    ?: candidates.firstOrNull()
            }
            .sortedBy { it.entry.name.lowercase() }
    }

    fun getLocalPluginsDirectory(): File = File(context.filesDir, "Cloudstream3/plugins").also { it.mkdirs() }
    fun getOnlinePluginsDirectory(repoHash: String): File = File(context.filesDir, "Extensions/$repoHash").also { it.mkdirs() }

    private fun fetchJson(url: String, maxBytes: Long = MAX_JSON_BYTES): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NSiO/1.0")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "HTTP $code saat membaca $url" }
            require(connection.contentLengthLong <= maxBytes) { "Respons dari $url terlalu besar." }
            val output = ByteArrayOutputStream()
            connection.inputStream.buffered().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= maxBytes) { "Respons dari $url terlalu besar." }
                    output.write(buffer, 0, count)
                }
            }
            return String(output.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
        } finally {
            connection.disconnect()
        }
    }

    private fun parsePluginEntries(json: String): List<CloudStreamPluginEntry> {
        val array = JSONArray(json)
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("url").trim()
            val internalName = item.optString("internalName").trim()
            if (url.isBlank() || internalName.isBlank()) return@mapNotNull null
            val authorsJson = item.optJSONArray("authors")
            val tvTypesJson = item.optJSONArray("tvTypes")
            CloudStreamPluginEntry(
                name = item.optString("name").ifBlank { internalName },
                internalName = internalName,
                version = item.optInt("version", 1),
                apiVersion = item.optInt("apiVersion", 1),
                status = item.optInt("status", 1),
                url = url,
                description = item.optString("description").ifBlank {
                    (0 until (tvTypesJson?.length() ?: 0)).joinToString(", ") { tvTypesJson!!.optString(it) }
                },
                authors = (0 until (authorsJson?.length() ?: 0)).map { authorsJson!!.optString(it) },
                tvTypes = (0 until (tvTypesJson?.length() ?: 0)).map { tvTypesJson!!.optString(it) },
                language = item.optString("language"),
                iconUrl = item.optString("iconUrl"),
                fileHash = item.optString("fileHash"),
                fileSize = item.optLong("fileSize", 0L)
            )
        }
    }

    private fun loadCloudStreamCatalog(sourceUrl: String): RepoManifest {
        val payload = fetchJson(sourceUrl).trim()
        if (payload.startsWith("[")) {
            val entries = parsePluginEntries(payload)
            return RepoManifest(
                name = "CloudStream Plugin List",
                description = "${entries.size} plugin ditemukan",
                pluginLists = listOf(sourceUrl),
                sourceUrl = sourceUrl,
                plugins = entries
            )
        }
        val root = JSONObject(payload)
        val pluginListsArray = root.optJSONArray("pluginLists")
            ?: throw IllegalArgumentException("Manifest tidak memiliki field pluginLists.")
        val pluginListUrls = (0 until pluginListsArray.length())
            .map { pluginListsArray.optString(it).trim() }
            .filter { it.startsWith("https://") || it.startsWith("http://") }
        require(pluginListUrls.isNotEmpty()) { "Manifest tidak memiliki URL plugins.json yang valid." }
        val entries = pluginListUrls.flatMap { listUrl ->
            val listJson = fetchJson(listUrl).trim()
            require(listJson.startsWith("[")) { "Daftar plugin dari $listUrl bukan JSON array." }
            parsePluginEntries(listJson)
        }.distinctBy { it.internalName to it.url }
        return RepoManifest(
            name = root.optString("name").ifBlank { "CloudStream Repository" },
            description = root.optString("description").ifBlank { "${entries.size} plugin ditemukan" },
            manifestVersion = root.optInt("manifestVersion", 1),
            pluginLists = pluginListUrls,
            sourceUrl = sourceUrl,
            plugins = entries
        )
    }

    suspend fun addRepository(name: String, url: String) = withContext(Dispatchers.IO) {
        val normalized = RepositoryCatalogPolicy.normalizeUrl(url)
            ?: throw IllegalArgumentException("URL repository tidak valid")
        require(_repositories.value.none { repo ->
            RepositoryCatalogPolicy.normalizeUrl(repositorySource(repo)) == normalized
        }) { "Repository ini sudah tersimpan." }
        val catalog = loadCloudStreamCatalog(normalized)
        val repo = catalog.copy(
            name = if (catalog.name == "CloudStream Plugin List") {
                name.trim().ifBlank { "Repositori Eksternal" }
            } else {
                catalog.name.ifBlank { name.trim().ifBlank { "Repositori Eksternal" } }
            },
            sourceUrl = normalized
        )
        updateRepositories { current -> current + repo }
    }

    suspend fun refreshRepositoryCatalog(repo: RepoManifest): RepoManifest = withContext(Dispatchers.IO) {
        val source = repositorySource(repo)
        require(source.isNotBlank()) { "URL repository tidak ditemukan." }
        val loaded = loadCloudStreamCatalog(source)
        val updated = loaded.copy(
            name = if (repo.isBuiltIn) repo.name else loaded.name,
            description = if (repo.isBuiltIn) repo.description else loaded.description,
            sourceUrl = source,
            isBuiltIn = repo.isBuiltIn
        )
        updateRepositories { current ->
            current.map { existing ->
                if (sameRepository(existing, repo)) updated else existing
            }
        }
        updated
    }

    /**
     * Refresh every saved repository independently. A failed upstream never replaces
     * its last-known-good manifest, and manually-added repositories remain untouched.
     */
    suspend fun refreshAllRepositoryCatalogs(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val detailed = refreshAllRepositoryCatalogsDetailed()
        detailed.refreshed to detailed.failures
    }

    /**
     * Refresh the curated catalog, every repository manifest, then update only the
     * plugins that the user already installed. The four steps share one mutex so a
     * background worker and a manual button press cannot run over each other.
     */
    suspend fun refreshAllRepositoriesAndPlugins(): RepositoryRefreshSummary = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            _isRefreshingRepositoryCatalog.value = true
            try {
                try {
                    syncRecommendedRepositories()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A remote catalog outage must not block refreshing saved repositories.
                }
                val detailed = refreshAllRepositoryCatalogsDetailed()
                val (pluginsUpdated, pluginUpdateFailures) = try {
                    autoUpdateInstalledCloudStreamPlugins()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    0 to 1
                }
                val summary = RepositoryRefreshSummary(
                    repositoriesRefreshed = detailed.refreshed,
                    repositoryFailures = detailed.failures,
                    pluginsUpdated = pluginsUpdated,
                    pluginUpdateFailures = pluginUpdateFailures,
                    outcomes = detailed.outcomes,
                    completedAt = System.currentTimeMillis()
                )
                _lastRepositoryRefreshAt.value = summary.completedAt
                _repositoryRefreshMessage.value = summary.message
                _repositoryRefreshOutcomes.value = summary.outcomes
                prefs.edit()
                    .putLong(KEY_LAST_REPOSITORY_REFRESH_AT, summary.completedAt)
                    .putString(KEY_LAST_REPOSITORY_REFRESH_MESSAGE, summary.message)
                    .apply()
                summary
            } finally {
                _isRefreshingRepositoryCatalog.value = false
            }
        }
    }

    suspend fun refreshRepositoriesIfStale(
        maxAgeMillis: Long = DEFAULT_REFRESH_MAX_AGE_MILLIS
    ): RepositoryRefreshSummary? {
        if (_isRefreshingRepositoryCatalog.value) return null
        val now = System.currentTimeMillis()
        if (!RepositoryCatalogPolicy.isStale(_lastRepositoryRefreshAt.value, now, maxAgeMillis)) return null
        return refreshAllRepositoriesAndPlugins()
    }

    private suspend fun syncRecommendedRepositories() {
        val bundled = readBundledRepositoryCatalog()?.let(RepositoryCatalogPolicy::parseCatalog)
        val remote = try {
            fetchJson(REMOTE_REPOSITORY_CATALOG_URL, MAX_CATALOG_BYTES)
                .let(RepositoryCatalogPolicy::parseCatalog)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val recommended = (remote ?: bundled)?.repositories
            ?: RepositoryCatalogPolicy.DEFAULT_REPOSITORIES
        updateRepositories { current ->
            RepositoryCatalogPolicy.merge(
                existing = current.map { it.toCatalogItem() },
                recommended = recommended,
                keepBuiltIn = { item -> item.plugins.any { isCloudStreamPluginInstalled(it) } }
            ).map { it.toRepoManifest() }
        }
    }

    private suspend fun refreshAllRepositoryCatalogsDetailed(): DetailedRepositoryRefresh = coroutineScope {
        val repositories = _repositories.value.toList()
        val semaphore = Semaphore(3)
        val results = repositories.map { repository ->
            async {
                semaphore.withPermit {
                    val source = repositorySource(repository)
                    if (source.isBlank()) {
                        return@withPermit RepositoryFetchResult(repository, null, "URL repository kosong")
                    }
                    try {
                        val loaded = loadCloudStreamCatalog(source)
                        val updated = loaded.copy(
                            name = if (repository.isBuiltIn) repository.name else loaded.name,
                            description = if (repository.isBuiltIn) repository.description else loaded.description,
                            sourceUrl = source,
                            isBuiltIn = repository.isBuiltIn
                        )
                        RepositoryFetchResult(repository, updated, null)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        RepositoryFetchResult(
                            repository = repository,
                            updated = null,
                            error = error.localizedMessage ?: "Gagal memuat repository"
                        )
                    }
                }
            }
        }.awaitAll()

        val successful = results.filter { it.updated != null }
        if (successful.isNotEmpty()) {
            updateRepositories { current ->
                var next = current
                successful.forEach { result ->
                    val updated = result.updated ?: return@forEach
                    next = next.map { existing ->
                        if (sameRepository(existing, result.repository)) updated else existing
                    }
                }
                next
            }
        }

        val outcomes = results.map { result ->
            RepositoryRefreshOutcome(
                repositoryName = result.repository.name,
                sourceUrl = repositorySource(result.repository),
                success = result.updated != null,
                pluginCount = result.updated?.plugins?.size ?: result.repository.plugins.size,
                error = result.error
            )
        }
        DetailedRepositoryRefresh(
            refreshed = successful.size,
            failures = results.size - successful.size,
            outcomes = outcomes
        )
    }

    private fun readBundledRepositoryCatalog(): String? = runCatching {
        context.assets.open(BUNDLED_REPOSITORY_CATALOG_ASSET)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    }.getOrNull()

    private fun repositorySource(repo: RepoManifest): String =
        repo.sourceUrl.ifBlank { repo.pluginLists.firstOrNull().orEmpty() }

    private fun sameRepository(first: RepoManifest, second: RepoManifest): Boolean {
        val firstSource = repositorySource(first)
        val secondSource = repositorySource(second)
        if (firstSource == secondSource) return true
        val normalizedFirst = RepositoryCatalogPolicy.normalizeUrl(firstSource)
        val normalizedSecond = RepositoryCatalogPolicy.normalizeUrl(secondSource)
        return normalizedFirst != null && normalizedFirst == normalizedSecond
    }

    private fun updateRepositories(transform: (List<RepoManifest>) -> List<RepoManifest>) {
        synchronized(repositoryWriteLock) {
            _repositories.value = transform(_repositories.value)
            saveRepositories()
        }
    }

    private fun RepoManifest.toCatalogItem(): RepositoryCatalogItem<CloudStreamPluginEntry> =
        RepositoryCatalogItem(
            name = name,
            description = description,
            manifestVersion = manifestVersion,
            pluginLists = pluginLists,
            sourceUrl = repositorySource(this),
            plugins = plugins,
            isBuiltIn = isBuiltIn
        )

    private fun RepositoryCatalogItem<CloudStreamPluginEntry>.toRepoManifest(): RepoManifest =
        RepoManifest(
            name = name,
            description = description,
            manifestVersion = manifestVersion,
            pluginLists = pluginLists,
            sourceUrl = sourceUrl,
            plugins = plugins,
            isBuiltIn = isBuiltIn
        )

    /**
     * Download newer .cs3 artifacts only for plugin identities that already have an
     * installed artifact. New/unselected plugins are never installed automatically.
     * The normal archive, HTTPS, size and optional SHA-256 checks still apply.
     */
    suspend fun autoUpdateInstalledCloudStreamPlugins(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        var updated = 0
        var failures = 0
        val candidates = _repositories.value
            .flatMap { repo -> repo.plugins.map { entry -> repo to entry } }
            .filter { (_, entry) -> entry.status != 0 && entry.version > 0 }
            .groupBy { (_, entry) -> entry.internalName.trim().lowercase() }

        candidates.forEach { (internalName, rows) ->
            val sample = rows.maxByOrNull { it.second.version }?.second ?: return@forEach
            val installedVersion = installedCloudStreamVersion(sample) ?: return@forEach
            if (sample.version <= installedVersion) return@forEach
            val safeName = sample.internalName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
            val rememberedSource = prefs.getString(repositorySourceKey(safeName), null)
            val distinctSources = rows.map { it.first.sourceUrl }.distinct()
            val selected = when {
                !rememberedSource.isNullOrBlank() -> rows
                    .filter { it.first.sourceUrl == rememberedSource }
                    .maxByOrNull { it.second.version }
                distinctSources.size == 1 -> rows.maxByOrNull { it.second.version }
                else -> null // Legacy installs with ambiguous publishers are not auto-switched.
            }?.second ?: return@forEach
            if (selected.version <= installedVersion) return@forEach
            try {
                installCloudStreamPlugin(selected)
                updated++
            } catch (_: Exception) {
                // Preserve the currently installed artifact and retry on the next sync.
                failures++
            }
        }
        updated to failures
    }

    /**
     * Downloads and validates a CloudStream .cs3 archive into app-private storage.
     * Artifact installation is separate from execution: no DEX code is run here.
     */
    suspend fun installCloudStreamPlugin(entry: CloudStreamPluginEntry): File = withContext(Dispatchers.IO) {
        require(entry.status != 0) { "Plugin ini dinonaktifkan oleh repository." }
        require(entry.version > 0 && entry.apiVersion > 0) {
            "Metadata versi plugin atau API tidak valid."
        }
        val uri = URI(entry.url)
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
            "Artifact plugin wajib menggunakan URL HTTPS."
        }
        val safeName = entry.internalName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80).ifBlank { throw IllegalArgumentException("Nama internal plugin tidak valid.") }
        val root = File(context.filesDir, "cloudstream_plugins").canonicalFile
        require(root.exists() || root.mkdirs()) { "Folder plugin tidak dapat dibuat." }
        val destination = File(root, "${safeName}-${entry.version}.cs3").canonicalFile
        require(destination.parentFile == root) { "Lokasi artifact tidak valid." }
        val temporary = File(root, ".${safeName}-${UUID.randomUUID()}.download")
        val connection = (URL(entry.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NSiO/1.0")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "Unduhan plugin gagal: HTTP $code" }
            require(connection.url.protocol.equals("https", ignoreCase = true)) {
                "Unduhan dialihkan ke koneksi non-HTTPS."
            }
            require(connection.contentLengthLong <= MAX_CLOUDSTREAM_ARTIFACT_BYTES) {
                "Ukuran plugin melebihi batas 128 MB."
            }
            var total = 0L
            temporary.outputStream().buffered().use { output ->
                connection.inputStream.buffered().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_CLOUDSTREAM_ARTIFACT_BYTES) {
                            "Ukuran plugin melebihi batas 128 MB."
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(total > 0L) { "File plugin kosong." }
            // Repository fileSize is advisory and can become stale when an artifact
            // is rebuilt or mirrored. Enforce the actual download limit above; use
            // SHA-256 (when supplied) as the authoritative integrity check below.
            // A metadata-size mismatch alone must not block an otherwise valid .cs3.
            val rawHash = entry.fileHash.trim()
            val expectedHash = rawHash
                .removePrefix("sha256:")
                .removePrefix("sha256-")
                .trim()
            if (rawHash.isNotBlank()) {
                require(expectedHash.matches(Regex("(?i)[a-f0-9]{64}"))) {
                    "Format fileHash repository tidak didukung; hanya SHA-256 yang diterima."
                }
                val sha256 = java.security.MessageDigest.getInstance("SHA-256")
                temporary.inputStream().buffered().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        sha256.update(buffer, 0, count)
                    }
                }
                val digest = sha256.digest().joinToString("") { "%02x".format(it) }
                if (!digest.equals(expectedHash, ignoreCase = true)) {
                    // Some repositories publish a new artifact without refreshing
                    // plugins.json. When the declared size is stale too, the whole
                    // metadata row is outdated; the archive still has to pass the
                    // strict manifest/ZIP validation below. A hash mismatch with a
                    // matching size is never accepted because it may mean tampering.
                    val metadataSizeIsStale =
                        CloudStreamInstallPolicy.shouldAcceptHashMismatch(entry.fileSize, total)
                    if (!metadataSizeIsStale) {
                        throw IllegalArgumentException("Verifikasi SHA-256 gagal. File plugin ditolak.")
                    }
                    android.util.Log.w(
                        "NSiO.PluginInstall",
                        "Metadata SHA-256 ${entry.internalName} basi " +
                            "(fileSize ${entry.fileSize} vs $total); arsip tetap divalidasi."
                    )
                }
            }
            java.util.zip.ZipFile(temporary).use { zip ->
                CloudStreamArchivePolicy.validate(zip)
                val manifestEntry = zip.getEntry("manifest.json")
                    ?: throw IllegalArgumentException("Arsip .cs3 tidak memiliki manifest.json.")
                val dexEntry = zip.getEntry("classes.dex")
                    ?: throw IllegalArgumentException("Arsip .cs3 tidak memiliki classes.dex.")
                require(!manifestEntry.isDirectory && manifestEntry.size in 1..(64L * 1024L)) {
                    "Ukuran manifest.json tidak valid."
                }
                require(!dexEntry.isDirectory && dexEntry.size in 1..MAX_CLOUDSTREAM_ARTIFACT_BYTES) {
                    "Ukuran classes.dex tidak valid."
                }
                val manifestBytes = zip.getInputStream(manifestEntry).use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8 * 1024)
                    var manifestTotal = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        manifestTotal += count
                        require(manifestTotal <= 64 * 1024) {
                            "manifest.json melebihi batas 64 KB."
                        }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                val manifestText = String(manifestBytes, Charsets.UTF_8)
                val pluginClassName = JSONObject(manifestText).optString("pluginClassName").trim()
                require(pluginClassName.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+"))) {
                    "manifest.json tidak memiliki pluginClassName yang valid."
                }

                // ZIP central-directory sizes are attacker-controlled metadata. Count the
                // actual decompressed DEX bytes as well, so a forged size cannot bypass
                // the expansion limit or trigger an unbounded allocation during install.
                var dexTotal = 0L
                zip.getInputStream(dexEntry).buffered().use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        dexTotal += count
                        require(dexTotal <= MAX_CLOUDSTREAM_ARTIFACT_BYTES) {
                            "Data classes.dex hasil ekstraksi melebihi batas 128 MB."
                        }
                    }
                }
                require(dexTotal == dexEntry.size) {
                    "Ukuran classes.dex aktual tidak cocok dengan metadata ZIP."
                }
            }
            if (!temporary.renameTo(destination)) {
                temporary.copyTo(destination, overwrite = true)
                temporary.delete()
            }
            // Remember which repository supplied this installed artifact so automatic
            // updates cannot silently switch to a different publisher with the same name.
            val repositorySource = cloudStreamRepositorySource(entry)
            if (repositorySource.isNotBlank()) {
                prefs.edit()
                    .putString(repositorySourceKey(safeName), repositorySource)
                    .putInt(installedVersionKey(safeName), entry.version)
                    .apply()
            }
            refreshInstalledCloudStreamIndex()
            destination
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    fun isCloudStreamPluginInstalled(entry: CloudStreamPluginEntry): Boolean =
        hasInstalledCloudStreamPlugin(entry)

    fun isCloudStreamPluginVersionInstalled(entry: CloudStreamPluginEntry): Boolean =
        _installedCloudStreamVersions.value[safePluginName(entry)]?.contains(entry.version) == true

    private fun getCloudStreamArtifact(entry: CloudStreamPluginEntry): File? {
        val safeName = safePluginName(entry)
        val root = File(context.filesDir, "cloudstream_plugins").canonicalFile
        fun versionFile(version: Int): File? {
            val artifact = File(root, "$safeName-$version.cs3").canonicalFile
            return artifact.takeIf { it.parentFile == root && it.isFile && it.length() > 0L }
        }
        versionFile(entry.version)?.let { return it }
        // A newer catalog can arrive before its artifact finishes downloading. Fall back to
        // the newest installed artifact so an interrupted update does not break playback.
        val fallbackVersion = _installedCloudStreamVersions.value[safeName]?.maxOrNull() ?: return null
        return versionFile(fallbackVersion)
    }

    suspend fun uninstallCloudStreamPlugin(entry: CloudStreamPluginEntry) = withContext(Dispatchers.IO) {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File plugin tidak ditemukan.")
        // Remove provider registrations before deleting the DEX artifact and its optimized code.
        cloudStreamRuntime.unload(artifact)
        val removed = artifact.delete() || !artifact.exists()
        val optimizedCode = File(context.codeCacheDir, "cloudstream_plugins/${artifact.nameWithoutExtension}")
        optimizedCode.deleteRecursively()
        require(removed) { "File plugin tidak dapat dihapus dari penyimpanan aplikasi." }
        refreshInstalledCloudStreamIndex()
    }

    suspend fun loadCloudStreamPlugin(entry: CloudStreamPluginEntry): List<CloudStreamProviderInfo> {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.load(artifact)
    }

    suspend fun loadCloudStreamHomePage(
        entry: CloudStreamPluginEntry,
        page: Int = 1,
        sectionPages: Map<String, Int>? = null
    ): List<CloudStreamHomeSection> {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.loadHomePage(artifact, page, sectionPages)
    }

    suspend fun resolveCloudStreamExternalId(
        entry: CloudStreamPluginEntry,
        syncIdName: String,
        id: String
    ): List<CloudStreamResolvedId> {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.resolveLoadUrl(artifact, syncIdName, id)
    }

    suspend fun searchCloudStreamPlugin(
        entry: CloudStreamPluginEntry,
        query: String,
        page: Int = 1
    ): CloudStreamSearchPage {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.search(artifact, query, page)
    }

    suspend fun loadCloudStreamContent(
        entry: CloudStreamPluginEntry,
        providerName: String,
        url: String
    ): CloudStreamContent {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.loadContent(artifact, providerName, url)
    }

    suspend fun loadCloudStreamLinks(
        entry: CloudStreamPluginEntry,
        providerName: String,
        data: String
    ): List<CloudStreamStream> {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.loadLinks(artifact, providerName, data)
    }

    suspend fun resolveCloudStreamTrailer(
        entry: CloudStreamPluginEntry,
        providerName: String,
        trailer: CloudStreamTrailer
    ): List<CloudStreamStream> {
        val artifact = getCloudStreamArtifact(entry)
            ?: throw IllegalStateException("File .cs3 belum terpasang.")
        return cloudStreamRuntime.resolveTrailer(artifact, providerName, trailer)
    }

    suspend fun runCloudStreamExtractorVerifier(
        entry: CloudStreamPluginEntry,
        providerName: String,
        extractorData: String?
    ) {
        val artifact = getCloudStreamArtifact(entry) ?: return
        cloudStreamRuntime.runExtractorVerifier(artifact, providerName, extractorData)
    }

    suspend fun unloadCloudStreamPlugin(entry: CloudStreamPluginEntry) {
        getCloudStreamArtifact(entry)?.let { cloudStreamRuntime.unload(it) }
    }

    suspend fun installPluginFromManifest(manifest: PluginManifest) = withContext(Dispatchers.IO) {
        require(manifest.name.isNotBlank()) { "Manifest plugin tidak memiliki nama" }
        if (_installedPlugins.value.none { it.manifest?.name == manifest.name && it.manifest?.url == manifest.url }) {
            val plugin = object : Plugin() { init { this.manifest = manifest } }.apply { load(context) }
            _installedPlugins.value = _installedPlugins.value + plugin
            savePlugins()
        }
    }

    fun unloadPlugin(plugin: Plugin) {
        plugin.beforeUnload()
        _installedPlugins.value = _installedPlugins.value.filter { it !== plugin }
        savePlugins()
    }

    private fun loadRepositories() {
        val raw = prefs.getString(REPOSITORIES_KEY, null)
        val saved = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                    val urls = obj.optJSONArray("pluginLists") ?: JSONArray()
                    RepoManifest(
                        name = obj.optString("name", "Repositori"),
                        description = obj.optString("description"),
                        manifestVersion = obj.optInt("manifestVersion", 1),
                        pluginLists = (0 until urls.length()).map { urls.optString(it) }.filter { it.isNotBlank() },
                        sourceUrl = obj.optString("sourceUrl"),
                        plugins = obj.optJSONArray("plugins")?.let { entries ->
                            (0 until entries.length()).mapNotNull { index ->
                                entries.optJSONObject(index)?.let { item ->
                                    val authors = item.optJSONArray("authors")
                                    val types = item.optJSONArray("tvTypes")
                                    CloudStreamPluginEntry(
                                        item.optString("name"), item.optString("internalName"), item.optInt("version", 1),
                                        item.optInt("apiVersion", 1), item.optInt("status", 1), item.optString("url"),
                                        item.optString("description"), (0 until (authors?.length() ?: 0)).map { authors!!.optString(it) },
                                        (0 until (types?.length() ?: 0)).map { types!!.optString(it) }, item.optString("language"),
                                        item.optString("iconUrl"), item.optString("fileHash"), item.optLong("fileSize", 0L)
                                    )
                                }
                            }
                        }.orEmpty(),
                        isBuiltIn = obj.optBoolean("isBuiltIn", false)
                    )
                }
            }.getOrDefault(emptyList())
        }
        // Built-in repositories now come from a curated catalog that is updated remotely.
        // Merging (instead of appending) prevents duplicate entries when a URL changes and
        // keeps user-added repositories untouched.
        val merged = RepositoryCatalogPolicy.merge(
            existing = saved.map { it.toCatalogItem() },
            recommended = RepositoryCatalogPolicy.DEFAULT_REPOSITORIES,
            keepBuiltIn = { item -> item.plugins.any { isCloudStreamPluginInstalled(it) } }
        ).map { it.toRepoManifest() }
        _repositories.value = merged
        saveRepositories()
    }

    private fun saveRepositories() {
        val array = JSONArray()
        _repositories.value.forEach { repo ->
            array.put(JSONObject().apply {
                put("name", repo.name); put("description", repo.description); put("manifestVersion", repo.manifestVersion)
                put("pluginLists", JSONArray(repo.pluginLists))
                put("sourceUrl", repo.sourceUrl)
                put("isBuiltIn", repo.isBuiltIn)
                put("plugins", JSONArray().apply {
                    repo.plugins.forEach { plugin ->
                        put(JSONObject().apply {
                            put("name", plugin.name); put("internalName", plugin.internalName)
                            put("version", plugin.version); put("apiVersion", plugin.apiVersion)
                            put("status", plugin.status); put("url", plugin.url)
                            put("description", plugin.description); put("authors", JSONArray(plugin.authors))
                            put("tvTypes", JSONArray(plugin.tvTypes)); put("language", plugin.language)
                            put("iconUrl", plugin.iconUrl); put("fileHash", plugin.fileHash); put("fileSize", plugin.fileSize)
                        })
                    }
                })
            })
        }
        prefs.edit().putString(REPOSITORIES_KEY, array.toString()).apply()
    }

    /** Portable metadata for user-added repositories and installed CloudStream plugins. */
    fun exportBackupData(): JSONObject = JSONObject().apply {
        put("repositories", JSONArray().apply {
            _repositories.value.filterNot { it.isBuiltIn }.forEach { repo ->
                put(JSONObject().apply {
                    put("name", repo.name)
                    put("description", repo.description)
                    put("manifestVersion", repo.manifestVersion)
                    put("pluginLists", JSONArray(repo.pluginLists))
                    put("sourceUrl", repo.sourceUrl)
                    put("plugins", JSONArray().apply {
                        repo.plugins.forEach { plugin ->
                            put(JSONObject().apply {
                                put("name", plugin.name)
                                put("internalName", plugin.internalName)
                                put("version", plugin.version)
                                put("apiVersion", plugin.apiVersion)
                                put("status", plugin.status)
                                put("url", plugin.url)
                                put("description", plugin.description)
                                put("authors", JSONArray(plugin.authors))
                                put("tvTypes", JSONArray(plugin.tvTypes))
                                put("language", plugin.language)
                                put("iconUrl", plugin.iconUrl)
                                put("fileHash", plugin.fileHash)
                                put("fileSize", plugin.fileSize)
                            })
                        }
                    })
                })
            }
        })
        put("installedPlugins", JSONArray().apply {
            val root = File(context.filesDir, "cloudstream_plugins")
            root.listFiles()?.filter { it.isFile && it.name.endsWith(".cs3") }?.forEach { file ->
                val version = file.nameWithoutExtension.substringAfterLast('-', "").toIntOrNull() ?: return@forEach
                val internalName = file.nameWithoutExtension.substringBeforeLast('-')
                put(JSONObject().put("internalName", internalName).put("version", version))
            }
        })
    }

    /**
     * Restores repository metadata offline first, then attempts to fetch the previously
     * installed public plugin artifacts. Authentication is never fabricated or exported.
     */
    suspend fun restoreBackupData(payload: JSONObject): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val restoredRepositories = mutableListOf<RepoManifest>()
        val array = payload.optJSONArray("repositories") ?: JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val sourceUrl = item.optString("sourceUrl").trim()
            if (sourceUrl.isBlank()) continue
            val pluginLists = item.optJSONArray("pluginLists") ?: JSONArray()
            val entries = item.optJSONArray("plugins") ?: JSONArray()
            val plugins = (0 until entries.length()).mapNotNull { entryIndex ->
                val plugin = entries.optJSONObject(entryIndex) ?: return@mapNotNull null
                val authors = plugin.optJSONArray("authors") ?: JSONArray()
                val tvTypes = plugin.optJSONArray("tvTypes") ?: JSONArray()
                CloudStreamPluginEntry(
                    name = plugin.optString("name"),
                    internalName = plugin.optString("internalName"),
                    version = plugin.optInt("version", 1),
                    apiVersion = plugin.optInt("apiVersion", 1),
                    status = plugin.optInt("status", 1),
                    url = plugin.optString("url"),
                    description = plugin.optString("description"),
                    authors = (0 until authors.length()).map { authors.optString(it) },
                    tvTypes = (0 until tvTypes.length()).map { tvTypes.optString(it) },
                    language = plugin.optString("language"),
                    iconUrl = plugin.optString("iconUrl"),
                    fileHash = plugin.optString("fileHash"),
                    fileSize = plugin.optLong("fileSize", 0L)
                )
            }
            restoredRepositories += RepoManifest(
                name = item.optString("name").ifBlank { "Repositori pengguna" },
                description = item.optString("description"),
                manifestVersion = item.optInt("manifestVersion", 1),
                pluginLists = (0 until pluginLists.length()).map { pluginLists.optString(it) }.filter(String::isNotBlank),
                sourceUrl = sourceUrl,
                plugins = plugins,
                isBuiltIn = false
            )
        }
        val builtIns = _repositories.value.filter { it.isBuiltIn }
        val currentCustom = _repositories.value.filterNot { it.isBuiltIn }
        val mergedCustom = (restoredRepositories + currentCustom).distinctBy { it.sourceUrl.trim().lowercase() }
        _repositories.value = mergedCustom + builtIns
        saveRepositories()

        var restoredPlugins = 0
        var failedPlugins = 0
        val installed = payload.optJSONArray("installedPlugins") ?: JSONArray()
        for (index in 0 until installed.length()) {
            val item = installed.optJSONObject(index) ?: continue
            val internalName = item.optString("internalName")
            val version = item.optInt("version", 0)
            val entry = _repositories.value.asSequence()
                .flatMap { it.plugins.asSequence() }
                .firstOrNull {
                    it.internalName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80) == internalName &&
                        it.version == version && it.status != 0
                }
            if (entry == null) {
                failedPlugins++
                continue
            }
            try {
                if (!isCloudStreamPluginInstalled(entry)) installCloudStreamPlugin(entry)
                restoredPlugins++
            } catch (_: Exception) {
                failedPlugins++
            }
        }
        restoredPlugins to failedPlugins
    }

    /**
     * Restores NSiO-native plugin metadata placeholders. CloudStream .cs3
     * artifacts are managed and executed by CloudStreamPluginRuntime.
     */
    private fun loadInstalledPlugins() {
        val raw = prefs.getString(PLUGINS_KEY, null) ?: return
        runCatching {
            val array = JSONArray(raw)
            _installedPlugins.value = (0 until array.length()).mapNotNull { index ->
                val obj = array.optJSONObject(index) ?: return@mapNotNull null
                val manifest = PluginManifest(
                    name = obj.optString("name").trim(),
                    pluginClassName = obj.optString("pluginClassName"),
                    version = obj.optInt("version", 1),
                    description = obj.optString("description"),
                    url = obj.optString("url"),
                    author = obj.optString("author", "NSiO Community"),
                    iconUrl = obj.optString("iconUrl")
                )
                if (manifest.name.isBlank()) return@mapNotNull null
                object : Plugin() {
                    init {
                        this.manifest = manifest
                        this.filename = manifest.url
                        load(context)
                    }
                }
            }
        }.onFailure {
            // Keep the app usable if a previous plugin metadata file is malformed.
            _installedPlugins.value = emptyList()
        }
    }

    private fun savePlugins() {
        val array = JSONArray()
        _installedPlugins.value.mapNotNull { it.manifest }.forEach { manifest ->
            array.put(JSONObject().apply {
                put("name", manifest.name); put("pluginClassName", manifest.pluginClassName); put("version", manifest.version)
                put("description", manifest.description); put("url", manifest.url); put("author", manifest.author); put("iconUrl", manifest.iconUrl)
            })
        }
        prefs.edit().putString(PLUGINS_KEY, array.toString()).apply()
    }
}
