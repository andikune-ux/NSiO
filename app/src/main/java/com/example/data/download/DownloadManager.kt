package com.example.data.download

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.local.AppDatabase
import com.example.data.model.DownloadItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

class VideoDownloadManager private constructor(private val context: Context) {
    private val database = AppDatabase.getInstance(context)
    private val downloadDao = database.downloadDao()
    private val operationMutex = Mutex()
    private val _activeDownloads = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val activeDownloads: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _activeDownloads
    val downloads = downloadDao.getAllDownloads()

    companion object {
        const val KEY_URL = "download_url"
        const val KEY_TITLE = "download_title"
        const val KEY_ID = "download_id"
        const val KEY_MEDIA_ID = "download_media_id"
        const val KEY_PATH = "download_path"
        const val KEY_HEADERS = "download_headers"
        @Volatile private var INSTANCE: VideoDownloadManager? = null

        fun getInstance(context: Context): VideoDownloadManager = INSTANCE ?: synchronized(this) {
            INSTANCE ?: VideoDownloadManager(context.applicationContext).also { INSTANCE = it }
        }
    }

    suspend fun enqueueDownload(
        mediaId: String,
        title: String,
        url: String,
        requestHeaders: Map<String, String> = emptyMap()
    ) = withContext(Dispatchers.IO) { operationMutex.withLock {
        require(url.startsWith("http://") || url.startsWith("https://")) { "URL unduhan tidak valid" }
        val parsedUri = Uri.parse(url)
        val urlExtension = parsedUri.lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
        require(urlExtension != "m3u8" && urlExtension != "m3u") {
            "Unduhan HLS belum didukung. Tautan ini adalah playlist streaming, bukan file video langsung."
        }

        // Reuse an unfinished row for the same media URL instead of creating duplicate files/jobs.
        val existing = downloadDao.getResumableDownloadForMedia(mediaId, url)
        val item = if (existing != null) {
            val partial = File("${existing.localPath}.part")
            val bytes = if (partial.exists()) partial.length() else 0L
            if (existing.status != "DOWNLOADING") {
                val percent = if (existing.totalBytes > 0L) {
                    ((bytes * 100L) / existing.totalBytes).toInt().coerceIn(0, 99)
                } else existing.progressPercent.coerceIn(0, 99)
                downloadDao.updateProgress(
                    existing.id, "PENDING", percent, bytes, existing.totalBytes, existing.localPath
                )
            }
            existing
        } else {
            val safeTitle = title.trim().replace(Regex("[^a-zA-Z0-9._-]+"), "_").take(80).ifEmpty { "video" }
            val folder = File(context.getExternalFilesDir(null) ?: context.filesDir, "NSiO/Downloads")
            if (!folder.exists() && !folder.mkdirs()) throw IOException("Folder unduhan tidak dapat dibuat")
            val extension = urlExtension.takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "mp4"
            val localFile = File(folder, "$safeTitle-${UUID.randomUUID()}.$extension")
            DownloadItem(UUID.randomUUID().toString(), mediaId, title, url, localFile.absolutePath, "PENDING")
                .also { downloadDao.insertDownload(it) }
        }

        // Keep credentials out of the local download database. Non-secret
        // routing headers (such as Referer and Origin) remain available on resume.
        val persistedHeaders = requestHeaders.filterKeys { key ->
            !key.equals("Authorization", true) &&
                !key.equals("Proxy-Authorization", true) &&
                !key.equals("Cookie", true) &&
                !key.equals("Set-Cookie", true) &&
                !key.equals("X-API-Key", true) &&
                !key.equals("Api-Key", true)
        }
        val savedItem = item.copy(
            status = if (item.status == "DOWNLOADING") "DOWNLOADING" else "PENDING",
            requestHeadersJson = JSONObject(persistedHeaders).toString()
        )
        if (savedItem != item) downloadDao.updateDownload(savedItem)
        scheduleDownload(savedItem, requestHeaders)
    } }

    /** Save a Telegram file only when the user explicitly chooses Download. */
    suspend fun importCompletedDownload(
        mediaId: String,
        title: String,
        sourceFile: File,
        extension: String
    ): DownloadItem = withContext(Dispatchers.IO) {
        require(sourceFile.isFile && sourceFile.length() > 0L) { "File Telegram kosong atau tidak ditemukan." }
        val safeTitle = title.trim().replace(Regex("[^a-zA-Z0-9._-]+"), "_").take(80).ifEmpty { "telegram_media" }
        val folder = File(context.getExternalFilesDir(null) ?: context.filesDir, "NSiO/Downloads")
        if (!folder.exists() && !folder.mkdirs()) throw IOException("Folder unduhan tidak dapat dibuat")
        val safeExtension = extension.lowercase().filter(Char::isLetterOrDigit).take(8).ifBlank { "mp4" }
        val target = File(folder, "$safeTitle-${UUID.randomUUID()}.$safeExtension")
        sourceFile.copyTo(target, overwrite = false)
        val size = target.length()
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            mediaId = mediaId,
            title = title,
            url = "telegram://downloaded/$mediaId",
            localPath = target.absolutePath,
            status = "COMPLETED",
            progressPercent = 100,
            downloadedBytes = size,
            totalBytes = size
        )
        downloadDao.insertDownload(item)
        item
    }

    private fun scheduleDownload(item: DownloadItem, requestHeaders: Map<String, String>) {
        val input = Data.Builder()
            .putString(KEY_ID, item.id).putString(KEY_MEDIA_ID, item.mediaId)
            .putString(KEY_TITLE, item.title).putString(KEY_URL, item.url)
            .putString(KEY_PATH, item.localPath)
            .putString(KEY_HEADERS, JSONObject(requestHeaders).toString()).build()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<DownloadFileWorkManager>()
            .setInputData(input)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag("DOWNLOAD_${item.id}")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "NSIO_DOWNLOAD_${item.id}",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    suspend fun resumeDownload(id: String) = withContext(Dispatchers.IO) { operationMutex.withLock {
        awaitWorkerStopped(id)
        val item = downloadDao.getDownloadById(id) ?: throw IllegalArgumentException("Unduhan tidak ditemukan.")
        require(item.status == "PAUSED" || item.status == "PENDING") { "Hanya unduhan yang dijeda atau menunggu yang dapat dilanjutkan." }
        val bytes = File("${item.localPath}.part").length()
        val percent = if (item.totalBytes > 0L) ((bytes * 100L) / item.totalBytes).toInt().coerceIn(0, 99) else item.progressPercent.coerceIn(0, 99)
        val ready = item.copy(status = "PENDING", downloadedBytes = bytes, progressPercent = percent)
        downloadDao.updateDownload(ready)
        val headers = runCatching {
            val json = JSONObject(ready.requestHeadersJson)
            json.keys().asSequence().associateWith { json.optString(it) }
        }.getOrDefault(emptyMap())
        scheduleDownload(ready, headers)
    } }

    suspend fun retryDownload(id: String) = withContext(Dispatchers.IO) { operationMutex.withLock {
        // A worker may have persisted FAILED just before returning; wait for its terminal
        // WorkManager state before resetting files or enqueueing a replacement request.
        awaitWorkerStopped(id)
        val item = downloadDao.getDownloadById(id) ?: throw IllegalArgumentException("Unduhan tidak ditemukan.")
        require(item.status == "FAILED") { "Hanya unduhan gagal yang dapat dicoba ulang." }
        val retry = item.copy(
            status = "PENDING",
            progressPercent = 0,
            downloadedBytes = 0L,
            totalBytes = 0L,
            etag = "",
            lastModified = ""
        )
        File("${retry.localPath}.part").delete()
        downloadDao.updateDownload(retry)
        val headers = runCatching {
            val json = JSONObject(retry.requestHeadersJson)
            json.keys().asSequence().associateWith { json.optString(it) }
        }.getOrDefault(emptyMap())
        scheduleDownload(retry, headers)
    } }

    suspend fun pauseDownload(id: String) = withContext(Dispatchers.IO) { operationMutex.withLock {
        if (downloadDao.getDownloadById(id) == null) return@withLock
        awaitWorkerStopped(id)
        // Wait until the worker has stopped and closed its file stream before reading
        // the partial file or committing the PAUSED state.
        val latest = downloadDao.getDownloadById(id) ?: return@withLock
        if (latest.status == "DOWNLOADING" || latest.status == "PENDING") {
            val bytes = latest.localPath.takeIf { it.isNotBlank() }?.let { File("$it.part").length() } ?: 0L
            val total = latest.totalBytes
            val percent = if (total > 0L) ((bytes * 100L) / total).toInt().coerceIn(0, 99)
                else latest.progressPercent.coerceIn(0, 99)
            downloadDao.updateProgress(id, "PAUSED", percent, bytes, total, latest.localPath)
        }
        _activeDownloads.value = _activeDownloads.value - id
    } }

    suspend fun cancelDownload(id: String, deleteLocalFile: Boolean = true) = withContext(Dispatchers.IO) { operationMutex.withLock {
        awaitWorkerStopped(id)
        val latest = downloadDao.getDownloadById(id)
        if (deleteLocalFile) latest?.localPath?.takeIf { it.isNotBlank() }?.let { path ->
            File("$path.part").delete()
            if (latest.status != "COMPLETED") File(path).delete()
        }
        downloadDao.deleteById(id)
        _activeDownloads.value = _activeDownloads.value - id
    } }

    private suspend fun awaitWorkerStopped(id: String) {
        val tag = "DOWNLOAD_$id"
        val workManager = WorkManager.getInstance(context)
        workManager.cancelAllWorkByTag(tag)
        while (true) {
            val infos = workManager.getWorkInfosByTag(tag).get()
            if (infos.isEmpty() || infos.all { it.state.isFinished }) break
            delay(50)
        }
    }

    fun updateProgress(id: String, percent: Int) {
        _activeDownloads.value = _activeDownloads.value + (id to percent.coerceIn(0, 100))
    }
}

class DownloadFileWorkManager(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()

    @OptIn(InternalCoroutinesApi::class)
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(VideoDownloadManager.KEY_ID) ?: return@withContext Result.failure()
        val mediaId = inputData.getString(VideoDownloadManager.KEY_MEDIA_ID) ?: ""
        val title = inputData.getString(VideoDownloadManager.KEY_TITLE) ?: "Video"
        val url = inputData.getString(VideoDownloadManager.KEY_URL) ?: return@withContext Result.failure()
        val path = inputData.getString(VideoDownloadManager.KEY_PATH) ?: return@withContext Result.failure()
        val db = AppDatabase.getInstance(applicationContext).downloadDao()
        val manager = VideoDownloadManager.getInstance(applicationContext)
        val target = File(path)
        val partial = File("$path.part")
        try {
            val requestBuilder = Request.Builder().url(url).header("User-Agent", "NSiO/2.0")
            val headersJson = runCatching { JSONObject(inputData.getString(VideoDownloadManager.KEY_HEADERS) ?: "{}") }.getOrDefault(JSONObject())
            headersJson.keys().forEach { key ->
                val value = headersJson.optString(key)
                if (key.isNotBlank() && value.isNotBlank() && !key.equals("Host", true) &&
                    !key.equals("Content-Length", true) && !key.equals("Connection", true) &&
                    !key.equals("Range", true) && !key.equals("If-Range", true)) {
                    requestBuilder.header(key, value)
                }
            }
            val downloadItem = db.getDownloadById(id)
            var existingBytes = if (partial.exists()) partial.length() else 0L
            val savedEtag = downloadItem?.etag.orEmpty()
            val savedLastModified = downloadItem?.lastModified.orEmpty()
            val resumeValidator = selectResumeValidator(savedEtag, savedLastModified)

            // A partial file without a strong ETag or Last-Modified validator cannot
            // safely be joined to a later response.
            if (existingBytes > 0L && resumeValidator.isBlank()) {
                partial.delete()
                existingBytes = 0L
            }
            if (existingBytes > 0L) {
                requestBuilder.header("Range", "bytes=$existingBytes-")
                requestBuilder.header("If-Range", resumeValidator)
            }
            val call = client.newCall(requestBuilder.build())
            // WorkManager cancels the worker coroutine on pause/cancel. Cancel the
            // underlying OkHttp call at the cancellation signal so blocking reads end.
            currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                if (cause != null) call.cancel()
            }
            val response = call.execute()
            if (response.code == 416 && existingBytes > 0L) {
                val isAlreadyComplete = isVerifiedCompletedRange(
                    contentRange = response.header("Content-Range").orEmpty(),
                    existingBytes = existingBytes,
                    responseEtag = response.header("ETag").orEmpty(),
                    responseLastModified = response.header("Last-Modified").orEmpty(),
                    savedEtag = savedEtag,
                    savedLastModified = savedLastModified
                )
                response.close()
                if (isAlreadyComplete && partial.isFile && partial.length() == existingBytes) {
                    if (!partial.renameTo(target)) throw IOException("Gagal menyimpan file hasil resume")
                    db.updateProgress(id, "COMPLETED", 100, existingBytes, existingBytes, target.absolutePath)
                    manager.updateProgress(id, 100)
                    return@withContext Result.success()
                }
                // The saved partial is stale or the server no longer has that range.
                // Clear its validators and retry once from byte zero.
                partial.delete()
                db.updateValidators(id, "", "")
                throw IOException("Rentang unduhan lama sudah tidak tersedia; unduhan dimulai ulang")
            }
            if (!response.isSuccessful) {
                val responseCode = response.code
                response.close()
                throw DownloadHttpException(responseCode)
            }
            val contentType = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
            if (contentType == "text/html" || contentType == "application/json" || contentType.endsWith("+json")) {
                response.close()
                throw DownloadPermanentException("Server mengirim halaman web atau data JSON, bukan file media. Periksa tautan dan akses sumber.")
            }
            val finalPath = response.request.url.encodedPath.lowercase()
            if (contentType.contains("mpegurl") || contentType.contains("vnd.apple.mpegurl") ||
                finalPath.endsWith(".m3u8") || finalPath.endsWith(".m3u")) {
                response.close()
                throw DownloadPermanentException("Server mengirim playlist HLS, bukan file video langsung. Unduhan HLS belum didukung.")
            }
            val append = existingBytes > 0L && response.code == 206
            if (existingBytes == 0L && response.code == 206) {
                response.close()
                throw DownloadPermanentException("Server mengirim potongan file tanpa permintaan resume; unduhan dibatalkan agar file tidak terpotong.")
            }
            if (existingBytes > 0L && response.code != 206 && response.code != 200) {
                response.close()
                throw DownloadPermanentException("Server tidak mendukung kelanjutan unduhan")
            }
            var rangeTotalBytes: Long? = null
            var rangeExpectedBytes: Long? = null
            if (append) {
                val contentRange = response.header("Content-Range").orEmpty()
                val rangeMatch = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
                    .matchEntire(contentRange)
                val rangeStart = rangeMatch?.groupValues?.get(1)?.toLongOrNull()
                val rangeEnd = rangeMatch?.groupValues?.get(2)?.toLongOrNull()
                rangeTotalBytes = rangeMatch?.groupValues?.get(3)?.takeUnless { it == "*" }?.toLongOrNull()
                if (rangeStart != existingBytes || rangeEnd == null || rangeEnd < existingBytes ||
                    rangeTotalBytes == null || rangeEnd >= rangeTotalBytes) {
                    response.close()
                    throw DownloadPermanentException("Server mengirim rentang byte yang tidak sesuai; unduhan dihentikan agar file tidak rusak.")
                }
                rangeExpectedBytes = rangeEnd - existingBytes + 1L

                val responseEtag = response.header("ETag").orEmpty()
                val responseLastModified = response.header("Last-Modified").orEmpty()
                val validatorMatches = when {
                    savedEtag.isNotBlank() -> isStrongEntityTag(responseEtag) && savedEtag == responseEtag
                    savedLastModified.isNotBlank() -> responseLastModified.isNotBlank() && savedLastModified == responseLastModified
                    else -> false
                }
                if (!validatorMatches) {
                    response.close()
                    partial.delete()
                    db.updateValidators(id, "", "")
                    throw IOException("Versi file di server berubah atau tidak dapat diverifikasi. Unduhan akan dimulai ulang agar file tidak tercampur.")
                }
            }

            val responseEtag = response.header("ETag").orEmpty()
            val responseLastModified = response.header("Last-Modified").orEmpty()
            // RFC-compliant If-Range requires a strong entity-tag. If the server
            // only supplies a weak ETag, fall back to Last-Modified when available.
            db.updateValidators(
                id,
                responseEtag.takeIf(::isStrongEntityTag).orEmpty(),
                responseLastModified.takeIf { responseEtag.isBlank() || !isStrongEntityTag(responseEtag) }.orEmpty()
            )
            val body = response.body ?: run {
                response.close()
                throw IOException("Respons unduhan kosong")
            }
            val bodyLength = body.contentLength()
            if (append && bodyLength > 0L && rangeExpectedBytes != bodyLength) {
                response.close()
                throw DownloadPermanentException("Ukuran respons tidak cocok dengan Content-Range; unduhan dihentikan agar file tidak rusak.")
            }
            val total = when {
                append && rangeTotalBytes != null -> rangeTotalBytes!!
                append && bodyLength > 0L -> existingBytes + bodyLength
                bodyLength > 0L -> bodyLength
                else -> 0L // Unknown length: show indeterminate progress, then store actual size at EOF.
            }
            var downloaded = if (append) existingBytes else 0L
            db.updateProgress(id, "DOWNLOADING", if (total > 0L) ((downloaded * 100) / total).toInt() else 0, downloaded, total, target.absolutePath)
            body.byteStream().use { input ->
                (if (append) FileOutputStream(partial, true) else partial.outputStream()).buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var read: Int
                    while (input.read(buffer).also { read = it } >= 0) {
                        if (isStopped) {
                            // Flush buffered bytes before recording the resumable file length.
                            output.flush()
                            manager.updateProgress(id, 0)
                            val pausedBytes = partial.length()
                            val pausedPercent = if (total > 0L) ((pausedBytes * 100L) / total).toInt().coerceIn(0, 99) else 0
                            db.updateProgress(id, "PAUSED", pausedPercent, pausedBytes, total, target.absolutePath)
                            return@withContext Result.retry()
                        }
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        downloaded += read
                        val percent = if (total > 0) ((downloaded * 100) / total).toInt() else 0
                        manager.updateProgress(id, percent)
                        db.updateProgress(id, "DOWNLOADING", percent, downloaded, total, target.absolutePath)
                    }
                }
            }
            if (downloaded <= 0L) {
                throw DownloadPermanentException("File yang diterima kosong; periksa tautan unduhan.")
            }
            if (total > 0L && downloaded != total) {
                throw IOException("Unduhan tidak lengkap: ${downloaded} dari ${total} byte diterima")
            }
            if (!partial.renameTo(target)) throw IOException("Gagal menyimpan file hasil unduhan")
            db.updateProgress(id, "COMPLETED", 100, downloaded, downloaded, target.absolutePath)
            manager.updateProgress(id, 100)
            Result.success()
        } catch (e: Exception) {
            manager.updateProgress(id, 0)
            if (isStopped) {
                val pausedBytes = partial.length()
                val pausedTotal = db.getDownloadById(id)?.totalBytes ?: 0L
                val pausedPercent = if (pausedTotal > 0L) ((pausedBytes * 100L) / pausedTotal).toInt().coerceIn(0, 99) else 0
                db.updateProgress(id, "PAUSED", pausedPercent, pausedBytes, pausedTotal, target.absolutePath)
                return@withContext Result.retry()
            }
            val retryable = when (e) {
                is DownloadPermanentException -> false
                is DownloadHttpException -> e.statusCode == 408 || e.statusCode == 429 || e.statusCode in 500..599
                is IOException -> true // transient network/read failure
                else -> false
            }
            if (retryable) {
                // Preserve the known representation size and truthful progress across
                // transient HTTP/network failures so the next attempt can resume cleanly.
                val saved = db.getDownloadById(id)
                val partialBytes = if (partial.isFile) partial.length() else 0L
                val retryProgress = calculateRetryProgress(partialBytes, saved?.totalBytes ?: 0L)
                db.updateProgress(
                    id,
                    "PAUSED",
                    retryProgress.percent,
                    retryProgress.downloadedBytes,
                    retryProgress.totalBytes,
                    target.absolutePath
                )
                Result.retry()
            } else {
                partial.delete()
                db.updateProgress(id, "FAILED", 0, 0, 0, target.absolutePath)
                Result.failure(Data.Builder().putString("error", e.message ?: "Unduhan gagal").build())
            }
        }
    }
}


private class DownloadHttpException(val statusCode: Int) :
    IOException("Server mengembalikan HTTP $statusCode")

private class DownloadPermanentException(message: String) : Exception(message)


/**
 * HTTP 416 can mean the partial file already contains the entire representation.
 * Accept that case only when the server confirms the exact byte total and the
 * same entity validator used for the original partial download.
 */
internal fun isStrongEntityTag(value: String): Boolean {
    val tag = value.trim()
    if (tag.length < 2 || tag.first() != '"' || tag.last() != '"') return false
    val opaqueTag = tag.substring(1, tag.lastIndex)
    // RFC 9110 entity-tag opaque characters: !, # through ~, and obs-text.
    // Reject embedded quotes, spaces, control characters, and malformed values.
    return opaqueTag.all { char ->
        char == '!' || char.code in 0x23..0x7E || char.code in 0x80..0xFF
    }
}

internal fun selectResumeValidator(etag: String, lastModified: String): String =
    etag.takeIf(::isStrongEntityTag)?.trim()
        ?: lastModified.trim().takeIf { it.isNotEmpty() }.orEmpty()

internal fun isVerifiedCompletedRange(
    contentRange: String,
    existingBytes: Long,
    responseEtag: String,
    responseLastModified: String,
    savedEtag: String,
    savedLastModified: String
): Boolean {
    if (existingBytes <= 0L) return false
    val total = Regex("^bytes\\s+\\*/(\\d+)$", RegexOption.IGNORE_CASE)
        .matchEntire(contentRange.trim())?.groupValues?.get(1)?.toLongOrNull() ?: return false
    val validatorMatches = when {
        isStrongEntityTag(savedEtag) -> isStrongEntityTag(responseEtag) && savedEtag == responseEtag
        savedEtag.isBlank() && savedLastModified.isNotBlank() ->
            responseLastModified.isNotBlank() && savedLastModified == responseLastModified
        else -> false
    }
    return total == existingBytes && validatorMatches
}


internal data class DownloadRetryProgress(
    val percent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long
)

internal fun calculateRetryProgress(partialBytes: Long, knownTotalBytes: Long): DownloadRetryProgress {
    val downloaded = partialBytes.coerceAtLeast(0L)
    val total = knownTotalBytes.coerceAtLeast(0L)
    val percent = if (total > 0L) {
        ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
    } else {
        0
    }
    return DownloadRetryProgress(percent, downloaded, total)
}
