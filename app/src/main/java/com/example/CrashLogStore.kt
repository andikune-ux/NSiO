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
    private const val KEY_PENDING_ID = "pending_popup_id"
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
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var pendingId = prefs.getString(KEY_PENDING_ID, null)
        if (pendingId == null) {
            // One-time upgrade path: preserve the newest pre-existing alert, but
            // never promote older history after the user deletes that alert.
            pendingId = readHistory(context).firstOrNull()?.id.orEmpty()
            prefs.edit().putString(KEY_PENDING_ID, pendingId).commit()
        }
        if (pendingId.isBlank()) return null
        val summary = readHistory(context).firstOrNull { it.id == pendingId }
        if (summary == null) {
            prefs.edit().putString(KEY_PENDING_ID, "").commit()
            return null
        }
        val report = readReport(context, summary.id)
        if (report == null) {
            prefs.edit().remove(KEY_PENDING_ID).commit()
            return null
        }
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
            val editor = prefs.edit()
            if (prefs.getString(KEY_PENDING_ID, null) == id) {
                // Deleting the displayed incident must not promote an older history entry.
                editor.putString(KEY_PENDING_ID, "")
            }
            val latest = kept.maxByOrNull { it.optLong("timestamp") }
            if (latest == null) {
                editor.remove(KEY_LAST).remove(KEY_LAST_EVENT_AT)
            } else {
                val latestId = latest.optString("id")
                readReport(context, latestId)?.let { editor.putString(KEY_LAST, it) }
                editor.putLong(KEY_LAST_EVENT_AT, latest.optLong("timestamp"))
            }
            editor.commit()
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            directory(context).listFiles()?.forEach { it.delete() }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_ENTRIES).remove(KEY_LAST).remove(KEY_LAST_EVENT_AT).putString(KEY_PENDING_ID, "").commit()
        }
    }

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        // Legacy log migration may touch disk; keep it off the startup/main thread.
        thread(name = "NSiO-CrashLog-Migration", isDaemon = true) {
            runCatching { migrateLegacy(appContext) }
        }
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
                    // A single stack snapshot can be misleading if the UI recovers
                    // between the delayed heartbeat and watchdog sampling. Capture
                    // several snapshots so a persistent blocker is distinguishable
                    // from an idle looper or a delayed heartbeat.
                    val samples = mutableListOf<Pair<Long, String>>()
                    repeat(5) { index ->
                        val sampledAt = SystemClock.uptimeMillis()
                        val stack = mainThread.stackTrace.joinToString("\n") { frame -> "    at $frame" }
                            .ifBlank { "Main-thread stack trace tidak tersedia." }
                        samples += sampledAt to stack
                        if (index < 4) {
                            try {
                                Thread.sleep(350L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return@thread
                            }
                        }
                    }
                    val latestStall = SystemClock.uptimeMillis() - lastMainHeartbeat.get()
                    val idleLooperSamples = samples.count { (_, stack) ->
                        stack.contains("android.os.MessageQueue.nativePollOnce") &&
                            stack.contains("android.os.Looper.loop")
                    }
                    val now = System.currentTimeMillis()
                    save(context, buildString {
                        appendLine("NSiO ANR WATCHDOG LOG")
                        appendLine("Waktu: ${timestamp(now)}")
                        appendLine("Jenis: Keterlambatan heartbeat main thread")
                        appendLine("Durasi saat terdeteksi: ${stalledFor} ms")
                        appendLine("Durasi setelah pengambilan sampel: ${latestStall} ms")
                        appendLine("Thread: ${mainThread.name}")
                        appendLine("Sampel stack: ${samples.size}")
                        appendLine("Sampel saat Looper idle: ${idleLooperSamples}/${samples.size}")
                        appendLine()
                        appendLine("MAIN THREAD STACK SAMPLES")
                        samples.forEachIndexed { index, (sampledAt, stack) ->
                            appendLine()
                            appendLine("Sampel #${index + 1} — uptime ${sampledAt} ms")
                            appendLine(stack)
                        }
                        appendLine()
                        appendLine("INTERPRETASI")
                        if (idleLooperSamples == samples.size) {
                            appendLine("Semua sampel menunjukkan Looper sedang idle. Ini belum membuktikan main thread terblokir; kemungkinan heartbeat tertunda atau watchdog perlu ditinjau.")
                        } else {
                            appendLine("Setidaknya satu sampel menunjukkan main thread sedang menjalankan stack selain idle Looper. Periksa sampel berulang untuk mencari jalur yang menetap.")
                        }
                        appendLine("Log watchdog bukan pengganti Android ANR trace dari ApplicationExitInfo.")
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
            val pendingId = prefs.getString(KEY_PENDING_ID, null)
            val pendingTimestamp = entries.firstOrNull { it.optString("id") == pendingId }
                ?.optLong("timestamp") ?: 0L
            val lastEventAt = prefs.getLong(KEY_LAST_EVENT_AT, 0L)
            val editor = prefs.edit()
                .putString(KEY_ENTRIES, JSONArray(retained).toString())
            if (eventTime >= lastEventAt) {
                editor.putString(KEY_LAST, report)
                    .putLong(KEY_LAST_EVENT_AT, eventTime)
            }
            // Only a genuinely new, chronologically newer incident becomes the popup.
            // Older imported ANR records remain in history without resurfacing as alerts.
            if (eventTime >= pendingTimestamp) {
                editor.putString(KEY_PENDING_ID, id)
            }
            editor.commit()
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
