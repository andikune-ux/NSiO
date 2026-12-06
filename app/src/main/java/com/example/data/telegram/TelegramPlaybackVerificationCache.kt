package com.example.data.telegram

import java.util.concurrent.ConcurrentHashMap

/** Short-lived proof tied to an exact message and the active TDLib client generation. */
internal class TelegramPlaybackVerificationCache(private val ttlMillis: Long = 60_000L) {
    private data class Entry(val fileId: Int, val generation: Long, val verifiedAt: Long)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun remember(chatId: Long, messageId: Long, fileId: Int, clientGeneration: Long, nowMillis: Long) {
        if (chatId == 0L || messageId <= 0L || fileId <= 0 || clientGeneration < 0L) return
        entries[key(chatId, messageId)] = Entry(fileId, clientGeneration, nowMillis)
    }

    fun resolve(chatId: Long, messageId: Long, clientGeneration: Long, nowMillis: Long): Int? {
        val cacheKey = key(chatId, messageId)
        val entry = entries[cacheKey] ?: return null
        val age = nowMillis - entry.verifiedAt
        if (entry.generation != clientGeneration || age < 0L || age > ttlMillis) {
            entries.remove(cacheKey, entry)
            return null
        }
        return entry.fileId
    }

    fun invalidate(chatId: Long, messageId: Long) { entries.remove(key(chatId, messageId)) }
    private fun key(chatId: Long, messageId: Long) = "$chatId:$messageId"
}
