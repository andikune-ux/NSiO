package com.example.player.multiview

import android.net.Uri
import com.example.data.model.MediaItem
import com.example.player.normalizePlaybackUrl
import com.example.data.telegram.telegramPlaybackMimeType
import com.example.data.telegram.telegramPlaybackUrl

/** Public Google Drive links reuse NSiO's existing URL normalization policy. */
class GoogleDriveMultiviewAdapter : MultiviewSourceAdapter {
    override val kind = MultiviewSourceKind.GOOGLE_DRIVE

    override suspend fun resolve(request: MultiviewSourceRequest): MultiviewResolveResult {
        val candidates = listOfNotNull(
            request.mediaItem?.url,
            request.mediaItem?.sourceUrl,
            request.uri?.toString()
        ).filter { it.isNotBlank() }
        val raw = candidates.firstOrNull(::isGoogleDriveUri).orEmpty()
        if (raw.isBlank()) {
            return MultiviewResolveResult.Failure("Pilih tautan atau item Google Drive yang valid.")
        }
        val normalized = normalizePlaybackUrl(raw)
        return MultiviewResolveResult.Success(
            MultiviewResolvedSource(
                uri = Uri.parse(normalized),
                title = request.displayName.ifBlank { request.mediaItem?.title ?: "Google Drive" },
                requestHeaders = parseSourceHeaders(request.mediaItem),
                sourceKind = kind,
                mediaItem = request.mediaItem,
                isImage = request.mediaItem?.type.equals("PHOTO", ignoreCase = true)
            )
        )
    }

    private fun isGoogleDriveUri(value: String): Boolean {
        val host = runCatching { Uri.parse(value).host?.lowercase() }.getOrNull()
        return host == "drive.google.com" ||
            host == "docs.google.com" ||
            host == "drive.usercontent.google.com" ||
            host == "drive.googleusercontent.com"
    }
}

/** SAF/content URIs keep their granted URI permission; no filesystem path conversion. */
class LocalFileMultiviewAdapter : MultiviewSourceAdapter {
    override val kind = MultiviewSourceKind.LOCAL_FILE

    override suspend fun resolve(request: MultiviewSourceRequest): MultiviewResolveResult {
        val raw = request.mediaItem?.url.orEmpty()
        val uri = request.uri ?: runCatching { Uri.parse(raw) }.getOrNull()
            ?: return MultiviewResolveResult.Failure("Pilih file lokal terlebih dahulu.")
        val resolvedUri = when {
            uri.scheme == "content" || uri.scheme == "file" -> uri
            raw.startsWith("/") -> Uri.fromFile(java.io.File(raw))
            else -> null
        } ?: return MultiviewResolveResult.Failure("File lokal harus memakai URI content://, file://, atau path lokal.")
        return MultiviewResolveResult.Success(
            MultiviewResolvedSource(
                uri = resolvedUri,
                title = request.displayName.ifBlank { request.mediaItem?.title ?: "File lokal" },
                mimeType = request.mediaItem?.extraInfo?.takeIf { it.startsWith("image/", ignoreCase = true) },
                sourceKind = kind,
                mediaItem = request.mediaItem,
                isImage = request.mediaItem?.type.equals("PHOTO", ignoreCase = true) ||
                    request.mediaItem?.extraInfo?.startsWith("image/", ignoreCase = true) == true
            )
        )
    }
}

/**
 * CloudStream is intentionally injected from NSiO's current PluginManager flow.
 * The callback must return the selected resolved stream with its real headers,
 * MIME type and any DRM metadata supported by the player integration.
 */
class CloudStreamMultiviewAdapter(
    private val resolvePluginMedia: suspend (MediaItem) -> MultiviewResolveResult
) : MultiviewSourceAdapter {
    override val kind = MultiviewSourceKind.CLOUDSTREAM

    override suspend fun resolve(request: MultiviewSourceRequest): MultiviewResolveResult {
        val item = request.mediaItem
            ?: return MultiviewResolveResult.Failure("Pilih konten dari katalog plugin CloudStream.")
        if (!item.sourceType.equals("CLOUDSTREAM", ignoreCase = true)) {
            return MultiviewResolveResult.Failure("Item yang dipilih bukan konten CloudStream.")
        }
        return resolvePluginMedia(item)
    }
}

/**
 * Telegram catalog rows are resolved through the canonical TDLib media URI.
 * Never fall back to an old CDN URL: Telegram playback must use message identity.
 */
class TelegramMultiviewAdapter : MultiviewSourceAdapter {
    override val kind = MultiviewSourceKind.TELEGRAM

    override suspend fun resolve(request: MultiviewSourceRequest): MultiviewResolveResult {
        val item = request.mediaItem
            ?: return MultiviewResolveResult.Failure("Pilih video dari koleksi Telegram NSiO.")
        if (!item.sourceType.startsWith("TELEGRAM", ignoreCase = true)) {
            return MultiviewResolveResult.Failure("Item yang dipilih bukan media Telegram.")
        }
        if (!item.type.equals("VIDEO", ignoreCase = true)) {
            return MultiviewResolveResult.Failure("MultiView Telegram hanya mendukung video.")
        }
        val telegramUrl = telegramPlaybackUrl(item.url, item.extraInfo)
            ?: return MultiviewResolveResult.Failure(
                "Identitas pesan Telegram belum lengkap. Sinkronkan ulang playlist Telegram terlebih dahulu."
            )
        val declaredMimeType = item.extraInfo.split('&').firstNotNullOfOrNull { part ->
            part.takeIf { it.startsWith("mimeType=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.takeIf { it.isNotBlank() }
        }
        return MultiviewResolveResult.Success(
            MultiviewResolvedSource(
                uri = Uri.parse(telegramUrl),
                title = request.displayName.ifBlank { item.title.ifBlank { "Video Telegram" } },
                mimeType = telegramPlaybackMimeType(declaredMimeType, telegramUrl),
                sourceKind = kind,
                mediaItem = item
            )
        )
    }
}

private fun parseSourceHeaders(item: MediaItem?): Map<String, String> {
    if (item == null) return emptyMap()
    val headers = item.extraInfo.split('&').mapNotNull { part ->
        val separator = part.indexOf('=')
        if (separator <= 0) null
        else part.substring(0, separator).trim() to part.substring(separator + 1).trim()
    }.filter { it.first.isNotBlank() && it.second.isNotBlank() }.toMap().toMutableMap()
    if (item.sourceUrl.startsWith("http", ignoreCase = true)) {
        headers.putIfAbsent("Referer", item.sourceUrl)
    }
    return headers
}
