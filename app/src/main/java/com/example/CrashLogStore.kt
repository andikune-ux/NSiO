package com.example

import android.app.ActivityManager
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

object CrashLogStore {
    private const val PREFS = "nsio_crash_logs"
    private const val KEY_LAST = "last_crash"
    private const val KEY_LAST_EVENT_AT = "last_event_at"
    private const val ANR_THRESHOLD_MS = 5_000L
    private const val TRACE_LIMIT_BYTES = 512 * 1024

    private val installed = AtomicBoolean(false)

    fun read(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(KEY_LAST, null)
        ?.takeIf { it.isNotBlank() }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_LAST)
            .remove(KEY_LAST_EVENT_AT)
            .commit()
    }

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val stack = StringWriter().also { writer ->
                throwable.printStackTrace(PrintWriter(writer))
            }.toString()
            val stamp = timestamp(System.currentTimeMillis())
            save(
                appContext,
                "NSiO CRASH LOG\nWaktu: $stamp\nThread: ${thread.name}\n\n$stack",
                System.currentTimeMillis()
            )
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
                    save(
                        context,
                        buildString {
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
                        },
                        now
                    )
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
                val previousAnr = activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .firstOrNull { it.reason == ApplicationExitInfo.REASON_ANR }
                    ?: return@runCatching
                if (previousAnr.timestamp <= prefs.getLong(KEY_LAST_EVENT_AT, 0L)) return@runCatching

                val trace = runCatching {
                    previousAnr.traceInputStream?.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8 * 1024)
                        var total = 0
                        while (total < TRACE_LIMIT_BYTES) {
                            val read = input.read(buffer, 0, minOf(buffer.size, TRACE_LIMIT_BYTES - total))
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            total += read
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
            }
        }
    }

    private fun save(context: Context, report: String, eventTime: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST, report)
            .putLong(KEY_LAST_EVENT_AT, eventTime)
            .commit()
    }

    private fun timestamp(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(time))
}
