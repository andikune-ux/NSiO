package com.example.data.telegram

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/**
 * Unbounded, metadata-only Telegram media catalog.
 * Kept in SQLite rather than SharedPreferences so large channels do not hit
 * SharedPreferences' Binder transaction limits. Video bytes are never stored here.
 */
internal class TelegramMediaCatalogStore(context: Context) :
    SQLiteOpenHelper(
        context.applicationContext,
        File(context.applicationContext.filesDir, "telegram/telegram_media_catalog.db")
            .apply { parentFile?.mkdirs() }.absolutePath,
        null,
        2
    ) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE media_candidates (
                chat_id INTEGER NOT NULL,
                message_id INTEGER NOT NULL,
                title TEXT NOT NULL,
                file_id INTEGER NOT NULL,
                is_photo INTEGER NOT NULL,
                mime_type TEXT NOT NULL,
                caption TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                thumbnail_file_id INTEGER NOT NULL,
                PRIMARY KEY(chat_id, message_id)
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX idx_telegram_media_chat_created ON media_candidates(chat_id, created_at DESC)")
        createTitleNumberTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createTitleNumberTables(db)
    }

    private fun createTitleNumberTables(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS media_title_numbers (
            chat_id INTEGER NOT NULL,
            message_id INTEGER NOT NULL,
            number INTEGER NOT NULL,
            PRIMARY KEY(chat_id, message_id),
            UNIQUE(chat_id, number)
        )""".trimIndent())
    }

    fun upsert(
        chatId: Long,
        mediaItems: List<TelegramClientManager.TelegramMedia>,
        sourceTitle: String
    ) {
        if (mediaItems.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            mediaItems.forEach { media ->
                val captionTitle = media.caption.lineSequence().firstOrNull()?.trim()
                    ?.takeIf { it.isNotBlank() }?.take(120)
                val generatedTitle = if (!media.isPhoto && captionTitle == null) {
                    val existingNumber = db.rawQuery(
                        "SELECT number FROM media_title_numbers WHERE chat_id = ? AND message_id = ?",
                        arrayOf(chatId.toString(), media.messageId.toString())
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }
                    val number = existingNumber ?: run {
                        val next = db.rawQuery(
                            "SELECT COALESCE(MAX(number), 0) + 1 FROM media_title_numbers WHERE chat_id = ?",
                            arrayOf(chatId.toString())
                        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 1 }
                        val mapping = ContentValues().apply {
                            put("chat_id", chatId)
                            put("message_id", media.messageId)
                            put("number", next)
                        }
                        check(db.insertWithOnConflict("media_title_numbers", null, mapping, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                            "Unable to persist Telegram title number for message ${media.messageId}"
                        }
                        next
                    }
                    "${sourceTitle.ifBlank { "Telegram" }} $number"
                } else captionTitle ?: media.title
                val existingTitle = db.rawQuery(
                    "SELECT title FROM media_candidates WHERE chat_id = ? AND message_id = ?",
                    arrayOf(chatId.toString(), media.messageId.toString())
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }
                val existingTitleIsGeneric = existingTitle.isBlank() ||
                    existingTitle.equals("Video Telegram", true) ||
                    existingTitle.equals("Foto Telegram", true) ||
                    existingTitle.substringAfterLast('.').lowercase() in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v")
                val title = when {
                    !captionTitle.isNullOrBlank() -> captionTitle
                    !existingTitleIsGeneric -> existingTitle
                    generatedTitle.isNotBlank() -> generatedTitle
                    else -> media.title
                }
                val values = ContentValues().apply {
                    put("chat_id", chatId)
                    put("message_id", media.messageId)
                    put("title", title)
                    put("file_id", media.fileId)
                    put("is_photo", if (media.isPhoto) 1 else 0)
                    put("mime_type", media.mimeType)
                    put("caption", media.caption)
                    put("created_at", media.createdAt)
                    put("thumbnail_file_id", media.thumbnailFileId)
                }
                val rowId = db.insertWithOnConflict("media_candidates", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                check(rowId != -1L) { "Unable to persist Telegram media metadata for message ${media.messageId}" }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun list(chatId: Long): List<TelegramClientManager.TelegramMedia> {
        val result = ArrayList<TelegramClientManager.TelegramMedia>()
        readableDatabase.query(
            "media_candidates",
            arrayOf("message_id", "title", "file_id", "is_photo", "mime_type", "caption", "created_at", "thumbnail_file_id"),
            "chat_id = ?",
            arrayOf(chatId.toString()),
            null, null, "created_at DESC, message_id DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += TelegramClientManager.TelegramMedia(
                    chatId = chatId,
                    messageId = cursor.getLong(0),
                    title = cursor.getString(1).orEmpty(),
                    fileId = cursor.getInt(2),
                    isPhoto = cursor.getInt(3) != 0,
                    mimeType = cursor.getString(4).orEmpty(),
                    caption = cursor.getString(5).orEmpty(),
                    createdAt = cursor.getLong(6),
                    thumbnailFileId = cursor.getInt(7)
                )
            }
        }
        return result
    }

    fun remove(chatId: Long, messageIds: Set<Long>): Boolean {
        if (messageIds.isEmpty()) return true
        val db = writableDatabase
        db.beginTransaction()
        return try {
            messageIds.chunked(800).forEach { batch ->
                val placeholders = batch.joinToString(",") { "?" }
                db.delete("media_candidates", "chat_id = ? AND message_id IN ($placeholders)", (listOf(chatId.toString()) + batch.map(Long::toString)).toTypedArray())
            }
            db.setTransactionSuccessful()
            true
        } catch (_: Exception) {
            false
        } finally {
            db.endTransaction()
        }
    }

    fun clear(chatId: Long): Boolean = runCatching {
        writableDatabase.delete("media_candidates", "chat_id = ?", arrayOf(chatId.toString()))
        true
    }.getOrDefault(false)

    fun fileIds(chatId: Long, outsideChat: Boolean = false): Set<Int> {
        val result = LinkedHashSet<Int>()
        val selection = if (outsideChat) "chat_id != ?" else "chat_id = ?"
        readableDatabase.query(
            true, "media_candidates", arrayOf("file_id"), selection,
            arrayOf(chatId.toString()), null, null, null, null
        ).use { cursor ->
            while (cursor.moveToNext()) cursor.getInt(0).takeIf { it > 0 }?.let(result::add)
        }
        return result
    }
}
