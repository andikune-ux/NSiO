package com.example

import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object CrashLogStore {
    private const val PREFS = "nsio_crash_logs"
    private const val KEY_LAST = "last_crash"
    private const val KEY_TIMESTAMP = "last_report_timestamp"
    private const val ANR_THRESHOLD_MS = 5_000L

    @Volatile private var lastMainHeartbeat = 0L
    private val anrCaptured = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun read(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(KEY_LAST, null)
        ?.takeIf { it.isNotBlank() }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_LAST)
            .remove(KEY_TIMESTAMP)
            .commit()
    }

    fun install(context: Context) {
        collectHistoricalAnr(context)

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val stack = StringWriter().also { writer ->
                throwable.printStackTrace(PrintWriter(writer))
            }.toString()
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
            prefs.edit()
                .putString(KEY_LAST, "NSiO crash log\nWaktu: $stamp\nThread: ${thread.name}\n\n$stack")
                .putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                .commit()
            previous?.uncaughtException(thread, throwable)
        }
        startAnrWatchdog(context.applicationContext)
    }

    /**
     * Android records ANR process exits separately from uncaught exceptions.
     * Read the newest ANR record on next process start and persist its trace.
     */
    private fun collectHistoricalAnr(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastSavedTimestamp = prefs.getLong(KEY_TIMESTAMP, 0L)
        val exitInfo = runCatching {
            context.getSystemService(android.app.ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, null, 10)
                ?.firstOrNull { it.reason == ApplicationExitInfo.REASON_ANR && it.timestamp > lastSavedTimestamp }
        }.getOrNull() ?: return

        val trace = runCatching {
            exitInfo.traceInputStream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (total < 256 * 1024) {
                    val count = input.read(buffer, 0, minOf(buffer.size, 256 * 1024 - total))
                    if (count <= 0) break
                    output.write(buffer, 0, count)
                    total += count
                }
                output.toString(Charsets.UTF_8.name())
            }
        }.getOrNull().orEmpty()

        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
            .format(Date(exitInfo.timestamp))
        val report = buildString {
            appendLine("NSiO ANR — laporan dari Android")
            appendLine("Waktu: $stamp")
            appendLine("Proses: ${exitInfo.processName}")
            appendLine("Alasan keluar: ANR (Application Not Responding)")
            appendLine("Status proses: ${exitInfo.status}")
            appendLine("Kepentingan proses: ${exitInfo.importance}")
            appendLine("PSS: ${exitInfo.pss} KB • RSS: ${exitInfo.rss} KB")
            exitInfo.description?.takeIf { it.isNotBlank() }?.let { appendLine("Keterangan: $it") }
            appendLine()
            appendLine(if (trace.isBlank()) {
                "Android tidak menyediakan trace ANR untuk kejadian ini."
            } else {
                "=== ANR TRACE ===\n$trace"
            })
        }
        prefs.edit()
            .putString(KEY_LAST, report)
            .putLong(KEY_TIMESTAMP, exitInfo.timestamp)
            .commit()
    }

    /**
     * Captures the main-thread stack if the UI stops processing its heartbeat.
     * This is a diagnostic fallback; Android's ApplicationExitInfo remains the
     * authoritative record when the OS terminates a process for ANR.
     */
    private fun startAnrWatchdog(appContext: Context) {
        if (lastMainHeartbeat != 0L) return
        val heartbeat = object : Runnable {
            override fun run() {
                lastMainHeartbeat = SystemClock.elapsedRealtime()
                anrCaptured.set(false)
                mainHandler.postDelayed(this, 1_000L)
            }
        }
        mainHandler.post(heartbeat)

        Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(2_000L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                val stalledFor = SystemClock.elapsedRealtime() - lastMainHeartbeat
                if (lastMainHeartbeat > 0L && stalledFor >= ANR_THRESHOLD_MS &&
                    anrCaptured.compareAndSet(false, true)
                ) {
                    val mainThread = Looper.getMainLooper().thread
                    val stack = mainThread.stackTrace.joinToString("\n") { element -> "    at $element" }
                    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
                    val report = buildString {
                        appendLine("NSiO — dugaan ANR terdeteksi watchdog")
                        appendLine("Waktu: $stamp")
                        appendLine("Main thread tidak merespons selama sekitar $stalledFor ms.")
                        appendLine("Thread: ${mainThread.name}")
                        appendLine()
                        appendLine("=== MAIN THREAD STACK ===")
                        appendLine(stack.ifBlank { "Stack trace tidak tersedia." })
                        appendLine()
                        appendLine("Catatan: ini deteksi watchdog; konfirmasi ANR sistem dapat dilihat pada riwayat ApplicationExitInfo setelah proses dihentikan Android.")
                    }
                    val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    prefs.edit()
                        .putString(KEY_LAST, report)
                        .putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                        .commit()
                }
            }
        }, "NSiO-ANR-Watchdog").apply {
            isDaemon = true
            start()
        }
    }
}
