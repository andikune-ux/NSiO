package com.example

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

data class CrashLogSummary(
    val id: String,
    val timestamp: Long,
    val type: String
)

data class CrashLogEntry(
    val id: String,
    val timestamp: Long,
    val type: String,
    val report: String
)

object CrashLogStore {
    private const val PREFS = "nsio_crash_logs"
    private const val KEY_ENTRIES = "entries"
    private const val KEY_LAST = "last_crash"
    private const val KEY_LAST_EVENT_AT = "last_event_at"
    private const val KEY_LAST_IMPORTED_ANR_AT = "last_imported_anr_at"
    private const val ANR_THRESHOLD_MS = 5_000L
    private const val TRACE_LIMIT_BYTES = 512 * 1024
    private const val MAX_ENTRIES = 30
    private val installed = AtomicBoolean(false)
    private val lock = Any()

    private fun directory(context: Context): File =
        File(context.applicationContext.filesDir, "nsio_error_logs").apply { mkdirs() }

    fun read(context: Context): String? = readLatest(context)?.report

    fun readLatest(context: Context): CrashLogEntry? {
        migrateLegacy(context)
        val summary = readHistory(context).firstOrNull() ?: return null
        val report = readReport(context, summary.id) ?: return null
        return CrashLogEntry(summary.id, summary.timestamp, summary.type, report)
    }

    fun readEntry(context: Context, id: String): CrashLogEntry? {
        val summary = readHistory(context).firstOrNull { it.id == id } ?: return null
        val report = readReport(context, id) ?: return null
        return CrashLogEntry(summary.id, summary.timestamp, summary.type, report)
    }

    fun readReport(context: Context, id: String): String? {
        if (!id.matches(Regex("[0-9]+-[a-fA-F0-9-]+"))) return null
        return runCatching { File(directory(context), "$id.txt").takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun readHistory(context: Context): List<CrashLogSummary> {
        migrateLegacy(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val json = JSONArray(raw)
            (0 until json.length()).mapNotNull { index ->
                val item = json.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val timestamp = item.optLong("timestamp")
                val type = item.optString("type", "CRASH")
                if (id.isBlank() || timestamp <= 0L || !File(directory(context), "$id.txt").isFile) null
                else CrashLogSummary(id, timestamp, type)
            }.sortedByDescending { it.timestamp }
        }.getOrDefault(emptyList())
    }

    fun delete(context: Context, id: String) {
        synchronized(lock) {
            if (!id.matches(Regex("[0-9]+-[a-fA-F0-9-]+"))) return
            File(directory(context), "$id.txt").delete()
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val kept = readMetadata(prefs.getString(KEY_ENTRIES, null))
                .filterNot { it.optString("id") == id }
            prefs.edit().putString(KEY_ENTRIES, JSONArray(kept).toString()).commit()
            val latest = kept.firstOrNull()
            if (latest == null) prefs.edit().remove(KEY_LAST).commit()
            else {
                val latestId = latest.optString("id")
                readReport(context, latestId)?.let { prefs.edit().putString(KEY_LAST, it).commit() }
                prefs.edit().putLong(KEY_LAST_EVENT_AT, latest.optLong("timestamp")).commit()
            }
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            directory(context).listFiles()?.forEach { it.delete() }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_ENTRIES).remove(KEY_LAST).commit()
        }
    }

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        migrateLegacy(appContext)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val stack = StringWriter().also { writer ->
                throwable.printStackTrace(PrintWriter(writer))
            }.toString()
            val now = System.currentTimeMillis()
            save(appContext, "NSiO CRASH LOG\nWaktu: ${timestamp(now)}\nThread: ${thread.name}\n\n$stack", now)
            previous?.uncaughtException(thread, throwable)
        }
        startAnrWatchdog(appContext)
        capturePreviousAnrAsync(appContext)
    }

    private fun startAnrWatchdog(context: Context) {
        val mainHandler = Handler(Looper.getMainLooper())
        val lastMainHeartbeat = AtomicLong(SystemClock.uptimeMillis())
        val mainPulse = object : Runnable {
            override fun run() {
                lastMainHeartbeat.set(SystemClock.uptimeMillis())
                mainHandler.postDelayed(this, 250L)
            }
        }
        mainHandler.post(mainPulse)
        thread(name = "NSiO-ANR-Watchdog", isDaemon = true) {
            var reportedThisStall = false
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(500L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                val stalledFor = SystemClock.uptimeMillis() - lastMainHeartbeat.get()
                if (stalledFor >= ANR_THRESHOLD_MS && !reportedThisStall) {
                    reportedThisStall = true
                    val mainThread = Looper.getMainLooper().thread
                    val stack = mainThread.stackTrace.joinToString("\n") { frame -> "    at $frame" }
                        .ifBlank { "Main-thread stack trace tidak tersedia." }
                    val now = System.currentTimeMillis()
                    save(context, buildString {
                        appendLine("NSiO ANR WATCHDOG LOG")
                        appendLine("Waktu: ${timestamp(now)}")
                        appendLine("Jenis: Main thread tidak merespons")
                        appendLine("Durasi terdeteksi: ${stalledFor} ms")
                        appendLine("Thread: ${mainThread.name}")
                        appendLine()
                        appendLine("MAIN THREAD STACK TRACE")
                        append(stack)
                        appendLine()
                        appendLine()
                        append("Catatan: watchdog mendeteksi main thread macet. Periksa juga trace ANR Android jika tersedia.")
                    }, now)
                } else if (stalledFor < 1_000L) {
                    reportedThisStall = false
                }
            }
        }
    }

    private fun capturePreviousAnrAsync(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        thread(name = "NSiO-Previous-ANR-Reader", isDaemon = true) {
            runCatching {
                val activityManager = context.getSystemService(ActivityManager::class.java) ?: return@runCatching
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val lastImportedAt = prefs.getLong(KEY_LAST_IMPORTED_ANR_AT, 0L)
                val previousAnrs = activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .filter { it.reason == ApplicationExitInfo.REASON_ANR && it.timestamp > lastImportedAt }
                    .sortedBy { it.timestamp }
                previousAnrs.forEach { previousAnr ->
                    val trace = runCatching {
                        previousAnr.traceInputStream?.use { input ->
                            val output = ByteArrayOutputStream()
                            val buffer = ByteArray(8 * 1024)
                            var total = 0
                            while (total < TRACE_LIMIT_BYTES) {
                                val count = input.read(buffer, 0, minOf(buffer.size, TRACE_LIMIT_BYTES - total))
                                if (count <= 0) break
                                output.write(buffer, 0, count)
                                total += count
                            }
                            output.toString(Charsets.UTF_8.name())
                        }
                    }.getOrNull().orEmpty()
                    val report = buildString {
                        appendLine("NSiO ANDROID ANR REPORT")
                        appendLine("Waktu proses dihentikan: ${timestamp(previousAnr.timestamp)}")
                        appendLine("Jenis: Application Not Responding (ANR)")
                        appendLine("Proses: ${previousAnr.processName}")
                        appendLine("Deskripsi sistem: ${previousAnr.description ?: "Tidak tersedia"}")
                        appendLine("Status proses: ${previousAnr.status}")
                        appendLine("Memori PSS: ${previousAnr.pss} KB")
                        appendLine("Memori RSS: ${previousAnr.rss} KB")
                        appendLine()
                        appendLine("ANDROID ANR TRACE")
                        append(if (trace.isBlank()) "Trace ANR tidak disediakan Android pada perangkat ini." else trace)
                    }
                    save(context, report, previousAnr.timestamp)
                    prefs.edit().putLong(KEY_LAST_IMPORTED_ANR_AT, previousAnr.timestamp).commit()
                }
            }
        }
    }

    private fun save(context: Context, report: String, eventTime: Long) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val id = "$eventTime-${UUID.randomUUID()}"
            val type = if (report.contains("ANR", ignoreCase = true)) "ANR" else "CRASH"
            val target = File(directory(context), "$id.txt")
            val temp = File(directory(context), "$id.tmp")
            runCatching {
                temp.writeText(report, Charsets.UTF_8)
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            }.getOrElse {
                temp.delete()
                return
            }
            val entries = readMetadata(prefs.getString(KEY_ENTRIES, null))
            val next = listOf(JSONObject().put("id", id).put("timestamp", eventTime).put("type", type)) +
                entries.filterNot { it.optString("id") == id }
            val retained = next.take(MAX_ENTRIES)
            prefs.edit()
                .putString(KEY_ENTRIES, JSONArray(retained).toString())
                .putString(KEY_LAST, report)
                .putLong(KEY_LAST_EVENT_AT, maxOf(eventTime, prefs.getLong(KEY_LAST_EVENT_AT, 0L)))
                .commit()
            next.drop(MAX_ENTRIES).forEach { old -> File(directory(context), "${old.optString("id")}.txt").delete() }
        }
    }

    private fun migrateLegacy(context: Context) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_ENTRIES)) return
            val legacy = prefs.getString(KEY_LAST, null)?.takeIf { it.isNotBlank() } ?: run {
                prefs.edit().putString(KEY_ENTRIES, "[]").commit()
                return
            }
            val time = prefs.getLong(KEY_LAST_EVENT_AT, System.currentTimeMillis()).coerceAtLeast(1L)
            save(context, legacy, time)
        }
    }

    private fun readMetadata(raw: String?): List<JSONObject> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val json = JSONArray(raw)
            (0 until json.length()).mapNotNull { json.optJSONObject(it) }
        }.getOrDefault(emptyList())
    }

    private fun timestamp(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(time))
}
