package com.example.data.telegram

import java.net.URI

data class TelegramMessageIdentity(val chatId: Long, val messageId: Long)

/**
 * Recover stable Telegram message coordinates from any surviving local representation.
 * MediaItem IDs retain chat/message identity even when extraInfo was partially cleared.
 */
fun resolveTelegramMessageIdentity(
    itemId: String,
    extraInfo: String,
    mediaUrl: String,
    sourceUrl: String
): TelegramMessageIdentity? {
    val fields = extraInfo.split('&').mapNotNull { part ->
        val separator = part.indexOf('=')
        if (separator <= 0) null else part.substring(0, separator) to part.substring(separator + 1)
    }.toMap()

    fun pathSegments(value: String): List<String> =
        runCatching { URI(value).path.orEmpty().split('/').filter { it.isNotBlank() } }
            .getOrDefault(emptyList())

    val mediaPath = pathSegments(mediaUrl)
    val mediaIndex = mediaPath.indexOfFirst { it.equals("media", true) }
    val urlChatId = if (mediaIndex >= 0) mediaPath.getOrNull(mediaIndex + 1)?.toLongOrNull() else null
    val urlMessageId = if (mediaIndex >= 0) mediaPath.getOrNull(mediaIndex + 2)?.toLongOrNull() else null

    val sourcePath = pathSegments(sourceUrl)
    val sourceChatId = if (sourceUrl.startsWith("telegram://chat/", true)) {
        sourcePath.lastOrNull()?.toLongOrNull()
    } else null

    val idParts = itemId.split(':')
    val idChatId = if (idParts.size >= 4 && idParts.first().equals("telegram", true)) {
        idParts[idParts.lastIndex - 1].toLongOrNull()
    } else null
    val idMessageId = if (idParts.size >= 4 && idParts.first().equals("telegram", true)) {
        idParts.last().toLongOrNull()
    } else null

    val chatId = fields["chatId"]?.toLongOrNull() ?: urlChatId ?: sourceChatId ?: idChatId
    val messageId = fields["messageId"]?.toLongOrNull() ?: urlMessageId ?: idMessageId
    if (chatId == null || messageId == null || messageId <= 0L) return null
    return TelegramMessageIdentity(chatId, messageId)
}
