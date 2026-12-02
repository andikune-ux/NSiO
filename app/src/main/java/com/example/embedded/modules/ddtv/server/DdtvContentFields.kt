package com.example.embedded.modules.ddtv.server

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * DDTV payloads have changed field names between server revisions. Keep
 * catalog/detail parsing tolerant without guessing playback URLs.
 */
object DdtvContentFields {
    private val imageKeys = setOf(
        "cover_url", "cover", "cover_img", "cover_image", "cover_pic", "cover_path",
        "thumbnail", "thumbnail_url", "thumb", "thumb_url", "thumb_img", "thumb_path",
        "pic", "pic_url", "pic_thumb", "pic_path", "vod_pic", "vod_pic_url",
        "vod_pic_thumb", "vod_pic_slide", "vod_img",
        "image", "image_url", "image_path", "img", "img_url", "img_path",
        "poster", "poster_url", "poster_path",
        "photo", "photo_url", "banner", "banner_url", "preview",
        "preview_url", "picture", "picture_url", "snapshot", "snapshot_url"
    )
    private val imageContainerKeys = setOf(
        "data", "result", "info", "vod", "video", "item", "images", "covers",
        "vod_data", "vod_info", "vod_list", "video_info", "content"
    )
    private val imageBaseKeys = listOf(
        "image_domain", "img_domain", "pic_domain", "vod_pic_domain",
        "image_base", "img_base", "pic_base", "cdn", "domain", "host", "base_url"
    )

    fun id(video: JSONObject): Long {
        return sequenceOf("id", "video_id", "vod_id", "videoId", "vodId")
            .mapNotNull { key -> video.opt(key)?.toString()?.toLongOrNull() }
            .firstOrNull { it > 0L } ?: 0L
    }

    fun title(video: JSONObject, fallbackId: Long = id(video)): String {
        localizedTitle(video)?.let { return it }
        return sequenceOf(
            "title", "name", "video_name", "vod_name", "vod_title", "movie_name",
            "resource_name", "title_en", "title_ja", "code"
        )
            .map { video.optString(it, "").trim() }
            .firstOrNull { it.isNotBlank() && it != "null" }
            ?: "DDTV • Video $fallbackId"
    }

    private fun localizedTitle(video: JSONObject): String? {
        val titles = video.optJSONArray("titles") ?: return null
        val entries = (0 until minOf(titles.length(), 16))
            .mapNotNull { titles.optJSONObject(it) }
            .mapNotNull { entry ->
                val title = entry.optString("title", "").trim()
                if (title.isBlank() || title == "null") null
                else entry.optString("lang", "").trim().lowercase(Locale.ROOT) to title
            }
        for (lang in listOf("id", "en", "ja", "zh", "vi")) {
            entries.firstOrNull { it.first == lang }?.let { return it.second }
        }
        return entries.firstOrNull()?.second
    }

    fun imageUrl(vararg sources: JSONObject?): String {
        val present = sources.filterNotNull()
        // DDTV returns cover flags instead of URLs. The official player builds
        // `https://<cdn>/<code>/cover_full.jpg` (or `cover_thumb.jpg` /
        // `highlights_cover.jpg`), so derive it before falling back to generic
        // field scraping used by other module revisions.
        builtCoverUrl(present, preferFull = present.size > 1)?.let { return it }
        for (source in present) {
            val raw = findImage(source, 0) ?: continue
            normalizeImageUrl(raw, source)?.let { return it }
        }
        return ""
    }

    private fun builtCoverUrl(sources: List<JSONObject>, preferFull: Boolean): String? {
        val flags = sources.firstOrNull {
            it.has("cover_full") || it.has("cover_thumb") || it.has("highlights")
        } ?: sources.firstOrNull() ?: return null
        val rawCode = sequenceOf(flags, *sources.toTypedArray())
            .map { it.optString("code", "").trim() }
            .firstOrNull { it.isNotEmpty() } ?: return null
        val code = runCatching { DdtvServerUrlPolicy.validateVideoCode(rawCode) }.getOrNull()
            ?: return null
        val file = when {
            preferFull && flags.optBoolean("cover_full") -> "cover_full.jpg"
            flags.optBoolean("cover_thumb") -> "cover_thumb.jpg"
            flags.optBoolean("cover_full") -> "cover_full.jpg"
            flags.optBoolean("highlights") -> "highlights_cover.jpg"
            else -> return null
        }
        val hosts = sources.flatMap(::coverDomains)
        val host = hosts.firstOrNull { it.isDdtvHost() } ?: ddtvMirrorHosts.first()
        return "https://$host/$code/$file"
    }

    private fun coverDomains(source: JSONObject): List<String> {
        val hosts = mutableListOf<String>()
        source.optJSONArray("domains")?.let { domains ->
            for (index in 0 until minOf(domains.length(), 8)) {
                domains.optString(index, "").trim().takeIf { it.isNotEmpty() }?.let(hosts::add)
            }
        }
        source.optString("domain", "").trim().takeIf { it.isNotEmpty() }?.let(hosts::add)
        return hosts.mapNotNull { raw ->
            val candidate = if (raw.startsWith("https://", true)) raw else "https://$raw"
            runCatching { URI(candidate).host?.lowercase(Locale.ROOT) }.getOrNull()
                ?.takeIf { it.contains('.') }
        }
    }

    private fun String.isDdtvHost(): Boolean =
        this == "ddtvhd.com" || endsWith(".ddtvhd.com")

    fun formatDuration(raw: String): String {
        val seconds = raw.trim().toLongOrNull() ?: return raw
        if (seconds <= 0L) return raw
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val remaining = seconds % 60
        return when {
            hours > 0 -> "$hours j $minutes mnt"
            minutes > 0 -> "$minutes mnt $remaining dtk"
            else -> "$remaining dtk"
        }
    }

    fun formatCount(raw: String): String {
        val value = raw.trim().replace(".", "").replace(",", "").toLongOrNull() ?: return raw
        if (value < 1_000L) return value.toString()
        return when {
            value >= 1_000_000L -> String.format(Locale.US, "%.1f jt", value / 1_000_000.0)
            else -> String.format(Locale.US, "%.1f rb", value / 1_000.0)
        }.replace(".0 ", " ")
    }

    fun metadataValue(video: JSONObject, detail: JSONObject?, vararg keys: String): String {
        for (source in listOfNotNull(detail, video)) {
            for (key in keys) {
                val value = source.opt(key) ?: continue
                if (value == JSONObject.NULL) continue
                val text = when (value) {
                    is JSONArray -> (0 until value.length()).mapNotNull { index ->
                        when (val entry = value.opt(index)) {
                            is JSONObject -> sequenceOf(
                                "name_romaji", "name", "name_kanji", "name_kana",
                                "title", "value", "label"
                            ).map { entry.optString(it, "").trim() }
                                .firstOrNull { it.isNotBlank() && it != "null" }
                            else -> entry?.toString()?.trim()
                        }
                    }.filter { it.isNotBlank() && it != "null" }.joinToString(" • ")
                    is JSONObject -> sequenceOf(
                        "name_romaji", "name", "name_kanji", "name_kana",
                        "title", "value", "label"
                    ).map { value.optString(it, "").trim() }
                        .firstOrNull { it.isNotBlank() }.orEmpty()
                    else -> value.toString().trim()
                }
                if (text.isNotBlank() && text != "null") return text
            }
        }
        return ""
    }

    private fun findImage(value: Any?, depth: Int): String? {
        if (depth > 6) return null
        return when (value) {
            is JSONObject -> {
                val keys = value.keys()
                val entries = mutableListOf<Pair<String, Any?>>()
                while (keys.hasNext()) {
                    val key = keys.next()
                    entries += key.lowercase(Locale.ROOT) to value.opt(key)
                }
                entries.firstNotNullOfOrNull { (key, child) ->
                    if (key in imageKeys) candidateString(child, depth + 1)
                    else null
                } ?: entries.firstNotNullOfOrNull { (key, child) ->
                    if (child is JSONObject || child is JSONArray || key in imageContainerKeys) {
                        findImage(child, depth + 1)
                    } else null
                }
            }
            is JSONArray -> (0 until minOf(value.length(), 32))
                .firstNotNullOfOrNull { findImage(value.opt(it), depth + 1) }
            else -> null
        }
    }

    private fun candidateString(value: Any?, depth: Int): String? {
        if (depth > 6) return null
        return when (value) {
            is String -> value.trim().takeIf { it.isNotBlank() && it != "null" }
            is JSONObject -> {
                val keys = value.keys()
                val preferred = listOf("url", "src", "path", "image", "pic", "img", "value")
                preferred.firstNotNullOfOrNull { key ->
                    if (value.has(key)) candidateString(value.opt(key), depth + 1) else null
                } ?: run {
                    var found: String? = null
                    while (keys.hasNext() && found == null) found = candidateString(value.opt(keys.next()), depth + 1)
                    found
                }
            }
            is JSONArray -> (0 until minOf(value.length(), 16))
                .firstNotNullOfOrNull { candidateString(value.opt(it), depth + 1) }
            else -> null
        }
    }

    private fun normalizeImageUrl(raw: String, source: JSONObject): String? {
        val value = raw.replace("&amp;", "&").trim()
        if (value.length > 8_192 || value.contains('\n') || value.contains('\r')) return null
        val absolute = when {
            value.startsWith("https://", true) -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://", true) -> return null
            else -> {
                val base = imageBase(source) ?: return null
                runCatching { URI(base).resolve(value).toString() }.getOrNull() ?: return null
            }
        }
        return absolute.takeIf(DdtvServerUrlPolicy::isPublicHttps)
    }

    private fun imageBase(source: JSONObject): String? {
        for (key in imageBaseKeys) {
            val raw = source.optString(key, "").trim()
            if (raw.isBlank()) continue
            val candidate = if (raw.startsWith("https://", true)) raw else "https://$raw"
            runCatching { DdtvServerUrlPolicy.origin(candidate) }.getOrNull()?.let { return it }
        }
        val domainLists = listOf("domains", "image_urls", "img_urls", "pic_urls", "cdn_urls")
        for (listKey in domainLists) {
            val domains = source.optJSONArray(listKey) ?: continue
            for (index in 0 until minOf(domains.length(), 16)) {
                val raw = domains.optString(index, "").trim()
                val candidate = if (raw.startsWith("https://", true)) raw else "https://$raw"
                runCatching { DdtvServerUrlPolicy.origin(candidate) }.getOrNull()?.let { return it }
            }
        }
        return null
    }
}
