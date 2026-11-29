package com.example.data.telegram

/**
 * Explicit Telegram container mapping shared by catalog URLs and Media3 playback.
 * Unknown MIME values deliberately keep extractor sniffing enabled instead of
 * falsely labelling arbitrary video bytes as MP4.
 */
internal data class TelegramPlaybackFormat(
    val extension: String,
    val mimeType: String?
)

/** Infer a media MIME from the original filename when TDLib reports a generic binary MIME. */
internal fun telegramDocumentMimeType(rawMimeType: String?, fileName: String): String? {
    val mime = rawMimeType.orEmpty().substringBefore(';').trim().lowercase()
    if (mime.startsWith("video/") || mime.startsWith("image/")) return mime
    if (mime.isNotBlank() && mime !in setOf("application/octet-stream", "binary/octet-stream", "application/x-octet-stream", "application/unknown")) return null
    return when (fileName.substringAfterLast('.', "").trim().lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "3gp", "3g2" -> "video/3gpp"
        "mpeg", "mpg" -> "video/mpeg"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "avi" -> "video/x-msvideo"
        "wmv" -> "video/x-ms-wmv"
        "mpg", "mpeg" -> "video/mpeg"
        "ogv" -> "video/ogg"
        "wmv" -> "video/x-ms-wmv"
        "ogv" -> "video/ogg"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "avif" -> "image/avif"
        else -> null
    }
}
internal fun resolveTelegramPlaybackFormat(rawMimeType: String?): TelegramPlaybackFormat {
    val mime = rawMimeType.orEmpty().substringBefore(';').trim().lowercase()
    return when (mime) {
        "video/mp4", "application/mp4" -> TelegramPlaybackFormat("mp4", "video/mp4")
        "video/webm" -> TelegramPlaybackFormat("webm", "video/webm")
        "video/x-matroska", "video/matroska" -> TelegramPlaybackFormat("mkv", "video/x-matroska")
        "video/quicktime" -> TelegramPlaybackFormat("mov", "video/quicktime")
        "video/3gpp", "video/3gpp2" -> TelegramPlaybackFormat("3gp", mime)
        "video/mp2t" -> TelegramPlaybackFormat("ts", "video/mp2t")
        "video/x-flv" -> TelegramPlaybackFormat("flv", "video/x-flv")
        "video/x-msvideo" -> TelegramPlaybackFormat("avi", "video/x-msvideo")
        "video/x-ms-wmv" -> TelegramPlaybackFormat("wmv", "video/x-ms-wmv")
        "video/mpeg" -> TelegramPlaybackFormat("mpg", "video/mpeg")
        "video/ogg" -> TelegramPlaybackFormat("ogv", "video/ogg")
        "image/jpeg", "image/jpg" -> TelegramPlaybackFormat("jpg", "image/jpeg")
        "image/png" -> TelegramPlaybackFormat("png", "image/png")
        "image/webp" -> TelegramPlaybackFormat("webp", "image/webp")
        "image/gif" -> TelegramPlaybackFormat("gif", "image/gif")
        "image/avif" -> TelegramPlaybackFormat("avif", "image/avif")
        else -> TelegramPlaybackFormat("bin", null)
    }
}

internal fun telegramPlaybackMimeType(rawMimeType: String?, rawUrl: String): String? {
    resolveTelegramPlaybackFormat(rawMimeType).mimeType?.let { return it }
    val extension = runCatching {
        java.net.URI(rawUrl).path.substringAfterLast('.', "").lowercase()
    }.getOrDefault("")
    return when (extension) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "3gp", "3g2" -> "video/3gpp"
        "ts", "m2ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "avif" -> "image/avif"
        else -> null
    }
}

/**
 * Always route Telegram catalog rows through the TDLib-backed Media3 source.
 * Older catalog rows may still contain an expired HTTPS URL even though their
 * Telegram message/file identity is present in extraInfo.
 */
internal fun telegramPlaybackUrl(rawUrl: String, extraInfo: String): String? {
    val fields = extraInfo.split('&').mapNotNull { part ->
        val separator = part.indexOf('=')
        if (separator <= 0) null else part.substring(0, separator).trim() to part.substring(separator + 1).trim()
    }.toMap()
    val chatId = fields["chatId"]?.toLongOrNull()?.takeIf { it != 0L } ?: return null
    val messageId = fields["messageId"]?.toLongOrNull()?.takeIf { it > 0L } ?: return null
    val fileId = fields["fileId"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val urlExtension = runCatching {
        java.net.URI(rawUrl.trim()).path.orEmpty().substringAfterLast('.', "").lowercase()
    }.getOrDefault("").takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
    val mimeExtension = resolveTelegramPlaybackFormat(fields["mimeType"]).extension
    val extension = urlExtension ?: mimeExtension
    return "telegram://media/$chatId/$messageId/$fileId.$extension"
}
