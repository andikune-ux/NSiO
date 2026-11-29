package com.example.player

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors

data class TelegramPlaybackLog(
    val id: String,
    val timestamp: Long,
    val stage: String,
    val detail: String
) {
    val report: String
        get() = "NSiO • DIAGNOSTIK PEMUTARAN TELEGRAM\nWaktu: ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(timestamp))}\nTahap: $stage\n\n$detail"
}

/**
 * Small, bounded, local-only event history for diagnosing Telegram playback.
 * Never stores media bytes, message text, phone numbers, OTPs, or API credentials.
 */
object TelegramPlaybackDiagnostics {
    private const val PREFS = "nsio_telegram_playback_diagnostics"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 80
    private const val MAX_DETAIL_CHARS = 12_000
    private const val MAX_TOTAL_CHARS = 384 * 1024
    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NSiO-Telegram-Diagnostics").apply { isDaemon = true }
    }
    @Volatile private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun record(stage: String, detail: String) {
        val context = appContext ?: return
        val safeStage = sanitize(stage).take(100)
        val safeDetail = sanitize(detail).take(MAX_DETAIL_CHARS)
        writer.execute {
            runCatching {
                synchronized(lock) {
                    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val current = readArray(prefs)
                    val next = JSONArray()
                    val entry = JSONObject()
                        .put("id", "${System.currentTimeMillis()}-${UUID.randomUUID()}")
                        .put("timestamp", System.currentTimeMillis())
                        .put("stage", safeStage)
                        .put("detail", safeDetail)
                    next.put(entry)
                    var total = safeStage.length + safeDetail.length
                    for (index in 0 until current.length()) {
                        if (next.length() >= MAX_ENTRIES || total >= MAX_TOTAL_CHARS) break
                        val old = current.optJSONObject(index) ?: continue
                        val oldSize = old.optString("stage").length + old.optString("detail").length
                        if (total + oldSize > MAX_TOTAL_CHARS) break
                        next.put(old)
                        total += oldSize
                    }
                    prefs.edit().putString(KEY_ENTRIES, next.toString()).commit()
                }
            }
        }
    }

    fun readHistory(context: Context): List<TelegramPlaybackLog> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val json = JSONArray(raw)
            (0 until json.length()).mapNotNull { index ->
                val item = json.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val timestamp = item.optLong("timestamp")
                if (id.isBlank() || timestamp <= 0L) null
                else TelegramPlaybackLog(id, timestamp, item.optString("stage"), item.optString("detail"))
            }.sortedByDescending { it.timestamp }
        }.getOrDefault(emptyList())
    }

    fun readEntry(context: Context, id: String): TelegramPlaybackLog? =
        readHistory(context).firstOrNull { it.id == id }

    fun delete(context: Context, id: String) {
        writer.execute {
            runCatching {
                synchronized(lock) {
                    val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val kept = readHistory(context).filterNot { it.id == id }
                    val json = JSONArray()
                    kept.forEach { json.put(JSONObject().put("id", it.id).put("timestamp", it.timestamp).put("stage", it.stage).put("detail", it.detail)) }
                    prefs.edit().putString(KEY_ENTRIES, json.toString()).commit()
                }
            }
        }
    }

    fun clear(context: Context) {
        writer.execute {
            synchronized(lock) {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY_ENTRIES).commit()
            }
        }
    }

    fun exportAll(context: Context): String =
        readHistory(context).joinToString("\n\n----------------------------------------\n\n") { it.report }
            .ifBlank { "Belum ada riwayat diagnostik pemutaran Telegram." }

    private fun readArray(prefs: SharedPreferences): JSONArray =
        runCatching { JSONArray(prefs.getString(KEY_ENTRIES, "[]")) }.getOrDefault(JSONArray())

    private fun sanitize(value: String): String {
        var safe = value
        val patterns = listOf(
            Regex("(?i)(api[_ -]?hash|api[_ -]?key|access[_ -]?token|auth[_ -]?key|otp|phone[_ -]?number)(\\s*[:=]\\s*)[^\\s,;]+"),
            Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*"),
            Regex("(?i)(https?://[^\\s?]+)\\?[^\\s]+")
        )
        patterns.forEach { regex ->
            safe = regex.replace(safe) { match ->
                when {
                    match.value.contains("Bearer", true) -> "Bearer [REDACTED]"
                    match.value.contains("http", true) -> match.groupValues[1] + "?[REDACTED]"
                    else -> match.groupValues[1] + match.groupValues[2] + "[REDACTED]"
                }
            }
        }
        return safe
    }
}
