package com.example.data.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** A curated repository entry. Kept free of Android types so it can be unit tested. */
data class RecommendedRepository(
    val name: String,
    val description: String,
    val url: String
)

/** Generic repository snapshot used while merging curated and user repositories. */
data class RepositoryCatalogItem<T>(
    val name: String,
    val description: String,
    val manifestVersion: Int,
    val pluginLists: List<String>,
    val sourceUrl: String,
    val plugins: List<T>,
    val isBuiltIn: Boolean
)

data class RepositoryCatalogDocument(
    val version: Int,
    val updatedAt: String,
    val repositories: List<RecommendedRepository>
)

/**
 * Pure rules for validating and merging the remote/bundled repository catalog.
 *
 * The merge is intentionally conservative:
 * - user-added repositories are never removed,
 * - a curated repository keeps its last-known-good plugin snapshot until a refresh,
 * - a retired built-in is only dropped when it no longer has an installed plugin.
 */
object RepositoryCatalogPolicy {
    const val MAX_REPOSITORIES = 50
    private const val MAX_NAME_LENGTH = 80
    private const val MAX_DESCRIPTION_LENGTH = 240

    val DEFAULT_REPOSITORIES: List<RecommendedRepository> = listOf(
        RecommendedRepository(
            name = "CloudStream Official",
            description = "Provider resmi CloudStream (YouTube, Twitch, dan lainnya).",
            url = "https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json"
        ),
        RecommendedRepository(
            name = "iCH Indonesia",
            description = "Koleksi provider film dan serial Indonesia.",
            url = "https://raw.githubusercontent.com/ic-wan/cloudstream_repo/main/repo.json"
        ),
        RecommendedRepository(
            name = "TheAlyss",
            description = "Repositori provider CloudStream dari TheAlyss.",
            url = "https://raw.githubusercontent.com/TheAlyss/cloudstream-AlyssRepo/builds/repo.json"
        ),
        RecommendedRepository(
            name = "Adam Knight Mega",
            description = "Katalog komunitas multi-provider yang diperbarui aktif.",
            url = "https://raw.githubusercontent.com/admknight/CloudstreamExtensions/master/repo.json"
        ),
        RecommendedRepository(
            name = "Phisher",
            description = "Koleksi provider film, anime, dan serial yang diperbarui aktif.",
            url = "https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/builds/repo.json"
        ),
        RecommendedRepository(
            name = "doGior's Had Enough",
            description = "Provider film dan serial dari doGior.",
            url = "https://raw.githubusercontent.com/doGior/doGiorsHadEnough/builds/repo.json"
        ),
        RecommendedRepository(
            name = "Cs-Karma",
            description = "Repositori provider CloudStream komunitas.",
            url = "https://raw.githubusercontent.com/Kraptor123/Cs-Karma/master/repo.json"
        ),
        RecommendedRepository(
            name = "CakesTwix UK",
            description = "Provider khusus konten Inggris dan internasional.",
            url = "https://raw.githubusercontent.com/CakesTwix/cloudstream-extensions-uk/master/repo.json"
        ),
        RecommendedRepository(
            name = "Luna712",
            description = "Repositori provider tambahan dari Luna712.",
            url = "https://raw.githubusercontent.com/Luna712/Luna712-CloudStream-Extensions/master/repo.json"
        )
    )

    /**
     * Canonicalizes a repository URL so the same source cannot be added twice.
     * Only HTTP(S) URLs with a host are accepted.
     */
    fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val uri = URI(trimmed).normalize()
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.lowercase() ?: return null
            val port = when {
                scheme == "https" && uri.port == 443 -> -1
                scheme == "http" && uri.port == 80 -> -1
                else -> uri.port
            }
            var path = uri.path.orEmpty()
            if (path.length > 1 && path.endsWith('/')) path = path.dropLast(1)
            URI(scheme, uri.userInfo, host, port, path, uri.query, null).toASCIIString()
        }.getOrNull()
    }

    /**
     * Parses either `{ "repositories": [...] }` or a bare array. Invalid entries are
     * skipped; the whole document is rejected only when no usable entry remains.
     */
    fun parseCatalog(json: String): RepositoryCatalogDocument? {
        val payload = json.trim().removePrefix("\uFEFF")
        if (payload.isEmpty()) return null
        return runCatching {
            val root = if (payload.startsWith("[")) {
                JSONObject().put("repositories", JSONArray(payload))
            } else {
                JSONObject(payload)
            }
            val array = root.optJSONArray("repositories")
                ?: root.optJSONArray("repos")
                ?: return null
            val seen = linkedSetOf<String>()
            val repositories = buildList {
                for (index in 0 until minOf(array.length(), MAX_REPOSITORIES)) {
                    val item = array.optJSONObject(index) ?: continue
                    val url = normalizeUrl(item.optString("url").ifBlank { item.optString("sourceUrl") })
                        ?: continue
                    if (!url.startsWith("https://", ignoreCase = true)) continue
                    if (!seen.add(url)) continue
                    val name = item.optString("name").trim().take(MAX_NAME_LENGTH)
                    val description = item.optString("description").trim().take(MAX_DESCRIPTION_LENGTH)
                    add(
                        RecommendedRepository(
                            name = name.ifBlank { "Repository CloudStream" },
                            description = description,
                            url = url
                        )
                    )
                }
            }
            if (repositories.isEmpty()) return null
            RepositoryCatalogDocument(
                version = root.optInt("version", 1),
                updatedAt = root.optString("updatedAt"),
                repositories = repositories
            )
        }.getOrNull()
    }

    /**
     * Reconciles curated repositories with the saved snapshot. [keepBuiltIn] decides
     * whether a retired built-in still needs to stay because one of its plugins is installed.
     */
    fun <T> merge(
        existing: List<RepositoryCatalogItem<T>>,
        recommended: List<RecommendedRepository>,
        keepBuiltIn: (RepositoryCatalogItem<T>) -> Boolean
    ): List<RepositoryCatalogItem<T>> {
        val existingByUrl = linkedMapOf<String, RepositoryCatalogItem<T>>()
        existing.forEach { item ->
            val url = normalizeUrl(configuredSource(item)) ?: return@forEach
            existingByUrl.putIfAbsent(url, item)
        }

        val result = mutableListOf<RepositoryCatalogItem<T>>()
        val used = mutableSetOf<String>()
        recommended.forEach { repository ->
            val url = normalizeUrl(repository.url) ?: return@forEach
            if (!used.add(url)) return@forEach
            val current = existingByUrl[url]
            result += if (current == null) {
                RepositoryCatalogItem(
                    name = repository.name,
                    description = repository.description,
                    manifestVersion = 1,
                    pluginLists = listOf(url),
                    sourceUrl = url,
                    plugins = emptyList(),
                    isBuiltIn = true
                )
            } else {
                current.copy(
                    name = if (current.isBuiltIn) repository.name else current.name,
                    description = if (current.isBuiltIn) repository.description else current.description,
                    sourceUrl = url,
                    isBuiltIn = current.isBuiltIn
                )
            }
        }

        existing.forEach { item ->
            val url = normalizeUrl(configuredSource(item)) ?: return@forEach
            if (!used.add(url)) return@forEach
            if (!item.isBuiltIn || keepBuiltIn(item)) {
                result += item.copy(sourceUrl = url)
            }
        }
        return result
    }

    fun configuredSource(item: RepositoryCatalogItem<*>): String =
        item.sourceUrl.ifBlank { item.pluginLists.firstOrNull().orEmpty() }

    fun isStale(lastRefreshAt: Long, now: Long, maxAgeMillis: Long): Boolean {
        if (lastRefreshAt <= 0L) return true
        if (now < lastRefreshAt) return true
        return now - lastRefreshAt >= maxAgeMillis
    }
}
