package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.example.data.telegram.TelegramClientManager
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.math.min

/**
 * Media3 upstream for Telegram. Each read asks TDLib for only the next byte range;
 * CacheDataSource stores the returned bytes in the same bounded LRU cache as Drive.
 */
@UnstableApi
internal class TelegramTdlibDataSource(
    private val fileSizeProvider: (Int) -> Long = { id ->
        val file = TelegramClientManager.getFileBlocking(id)
        val local = file.local
        val localPath = local.path.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
        TelegramPlaybackDiagnostics.record(
            "Status file lokal TDLib",
            "fileId=$id; fileSize=${file.size}; pathExists=${localPath?.isFile == true}; pathLength=${localPath?.takeIf { it.isFile }?.length() ?: 0L}; downloadOffset=${local.downloadOffset}; downloadedPrefixSize=${local.downloadedPrefixSize}; downloading=${local.isDownloadingActive}; completed=${local.isDownloadingCompleted}"
        )
        file.size
    },
    private val identityResolver: (Long, Long, Int) -> Int = { _, _, fileId -> fileId },
    private val rangeReader: (Int, Long, Long) -> ByteArray = { id, offset, limit ->
        TelegramClientManager.readFileRangeBlocking(id, offset, limit)
    },
    private val beginStreamLease: () -> Boolean = { TelegramClientManager.beginMediaStream() },
    private val endStreamLease: () -> Unit = { TelegramClientManager.endMediaStream() }
) : DataSource {
    private var currentUri: Uri? = null
    private var fileId: Int = 0
    private var position: Long = 0L
    private var bytesRemaining: Long = 0L
    private var totalLength: Long = C.LENGTH_UNSET.toLong()
    private var chunk = ByteArray(0)
    private var chunkPosition = 0
    private var chunkLength = 0
    private var rangeRequestCount = 0
    private val readLifecycleLock = Any()
    private var streamLeaseHeld = false
    @Volatile private var closed = true
    private var activeReadThread: Thread? = null

    /** Release only after the range reader has actually left its critical section. */
    private fun releaseStreamLeaseIfIdle() {
        val shouldRelease = synchronized(readLifecycleLock) {
            if (closed && streamLeaseHeld && activeReadThread == null) {
                streamLeaseHeld = false
                true
            } else false
        }
        if (shouldRelease) endStreamLease()
    }

    override fun addTransferListener(transferListener: TransferListener) = Unit

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        if (!beginStreamLease()) {
            throw IOException("Cache Telegram sedang dibersihkan. Coba putar ulang sebentar lagi.")
        }
        streamLeaseHeld = true
        closed = false
        try {
            currentUri = dataSpec.uri
            val uri = dataSpec.uri
            TelegramPlaybackDiagnostics.record("Sumber dibuka", "Skema sumber=telegram; posisi=${dataSpec.position}; posisi absolut=${dataSpec.absoluteStreamPosition}; offset URI=${dataSpec.uriPositionOffset}; panjang=${dataSpec.length}; flags=${dataSpec.flags}")
            if (!uri.scheme.equals("telegram", ignoreCase = true) || !uri.host.equals("media", ignoreCase = true)) {
                throw IOException("Alamat internal media Telegram tidak valid.")
            }
            val identityParts = uri.pathSegments
            val chatId = identityParts.getOrNull(0)?.toLongOrNull()
            val messageId = identityParts.getOrNull(1)?.toLongOrNull()
            if (identityParts.size != 3 || chatId == null || messageId == null || messageId <= 0L) {
                throw IOException("Identitas chat atau pesan Telegram pada alamat media tidak valid.")
            }
            val expectedFileId = identityParts[2].substringBefore('.').toIntOrNull()
                ?.takeIf { it > 0 }
                ?: throw IOException("ID file Telegram tidak valid.")
            TelegramPlaybackDiagnostics.record("Validasi identitas", "Memverifikasi file Telegram. chatId akhir=${chatId.toString().takeLast(4)}, messageId akhir=${messageId.toString().takeLast(4)}, fileId awal=$expectedFileId")
            fileId = try {
                identityResolver(chatId, messageId, expectedFileId).takeIf { it > 0 }
                    ?: throw IOException("TDLib tidak memberikan ID file Telegram yang valid untuk pesan asal.")
            } catch (error: Exception) {
                TelegramPlaybackDiagnostics.record("Gagal validasi identitas", "fileId awal=$expectedFileId; ${error.javaClass.name}: ${error.message.orEmpty()}")
                throw IOException("Gagal memverifikasi identitas file Telegram dari pesan $chatId/$messageId.", error)
            }
            TelegramPlaybackDiagnostics.record("Identitas terverifikasi", "fileId=$fileId; ukuran byte dan sumber akan diperiksa berikutnya.")
            position = dataSpec.position
            if (position < 0L) throw IOException("Posisi pembacaan video Telegram tidak boleh negatif.")
            val metadataSize = try {
                fileSizeProvider(fileId)
            } catch (error: Exception) {
                throw IOException("Tidak dapat membaca metadata file Telegram.", error)
            }
            totalLength = metadataSize.takeIf { it > 0L } ?: C.LENGTH_UNSET.toLong()
            TelegramPlaybackDiagnostics.record("Metadata file", "fileId=$fileId; ukuran=${metadataSize} byte; posisi awal=$position")
            android.util.Log.d(
                "NSiO.Telegram",
                "Playback source ready: chatId=$chatId messageId=$messageId fileId=$fileId size=$metadataSize start=$position"
            )
            if (totalLength != C.LENGTH_UNSET.toLong() && position > totalLength) {
                throw IOException("Posisi baca melewati ukuran file Telegram.")
            }
            val remainingFromFile = if (totalLength != C.LENGTH_UNSET.toLong()) {
                (totalLength - position).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            bytesRemaining = when {
                dataSpec.length == C.LENGTH_UNSET.toLong() -> remainingFromFile
                remainingFromFile == Long.MAX_VALUE -> dataSpec.length
                else -> min(dataSpec.length, remainingFromFile)
            }
            return if (bytesRemaining == Long.MAX_VALUE) C.LENGTH_UNSET.toLong() else bytesRemaining
        } catch (error: Exception) {
            closed = true
            releaseStreamLeaseIfIdle()
            throw error
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("Pembacaan video Telegram sudah ditutup.")
        if (length == 0) return 0
        if (bytesRemaining == 0L || (totalLength != C.LENGTH_UNSET.toLong() && position >= totalLength)) {
            return C.RESULT_END_OF_INPUT
        }
        if (chunkPosition >= chunkLength) loadNextChunk()
        if (chunkLength <= 0) return C.RESULT_END_OF_INPUT

        val count = min(length, chunkLength - chunkPosition)
            .let { if (bytesRemaining == Long.MAX_VALUE) it else min(it.toLong(), bytesRemaining).toInt() }
        System.arraycopy(chunk, chunkPosition, buffer, offset, count)
        chunkPosition += count
        position += count
        if (bytesRemaining != Long.MAX_VALUE) bytesRemaining -= count
        return count
    }

    private fun loadNextChunk() {
        val wanted = when {
            bytesRemaining == Long.MAX_VALUE -> CHUNK_BYTES.toLong()
            else -> min(CHUNK_BYTES.toLong(), bytesRemaining)
        }
        if (wanted <= 0L) {
            chunkLength = 0
            return
        }
        val readingThread = Thread.currentThread()
        synchronized(readLifecycleLock) {
            if (closed) throw IOException("Pembacaan video Telegram sudah dibatalkan.")
            activeReadThread = readingThread
        }
        rangeRequestCount++
        if (rangeRequestCount <= 3 || position == 0L) {
            TelegramPlaybackDiagnostics.record("Permintaan rentang TDLib", "fileId=$fileId; offset=$position; limit=$wanted; ukuran total=$totalLength; permintaan ke=$rangeRequestCount")
        }
        chunk = try {
            rangeReader(fileId, position, wanted).also {
                if (closed || Thread.currentThread().isInterrupted) {
                    throw IOException("Pembacaan video Telegram sudah dibatalkan.")
                }
            }
        } catch (error: Exception) {
            var cause: Throwable? = error
            var interruptedCause = false
            while (cause != null) {
                if (cause is InterruptedException || cause is InterruptedIOException) {
                    interruptedCause = true
                    break
                }
                cause = cause.cause
            }
            val cancelled = closed || interruptedCause || Thread.currentThread().isInterrupted
            if (cancelled) {
                val cancellation = InterruptedIOException(
                    "Pembacaan rentang Telegram dibatalkan saat sumber Media3 ditutup (fileId=$fileId, byte=$position)."
                )
                cancellation.initCause(error)
                throw cancellation
            }
            TelegramPlaybackDiagnostics.record("Gagal membaca rentang TDLib", "fileId=$fileId; offset=$position; limit=$wanted; ${error.javaClass.name}: ${error.message.orEmpty()}")
            throw IOException("Gagal mengambil rentang video Telegram: fileId=$fileId, byte=$position.", error)
        } finally {
            synchronized(readLifecycleLock) {
                if (activeReadThread === readingThread) activeReadThread = null
            }
            releaseStreamLeaseIfIdle()
        }
        if (chunk.isEmpty()) {
            if (totalLength != C.LENGTH_UNSET.toLong() && position >= totalLength) {
                chunkLength = 0
                return
            }
            TelegramPlaybackDiagnostics.record("Rentang TDLib kosong", "TDLib mengembalikan 0 byte sebelum EOF. fileId=$fileId; offset=$position; ukuran total=$totalLength")
            android.util.Log.e(
                "NSiO.Telegram",
                "TDLib returned an empty non-EOF range: fileId=$fileId, byte=$position, totalLength=$totalLength"
            )
            throw IOException("TDLib mengembalikan rentang kosong sebelum akhir file (fileId=$fileId, byte=$position, totalLength=$totalLength).")
        }
        if (rangeRequestCount <= 3) {
            TelegramPlaybackDiagnostics.record("Rentang TDLib diterima", "fileId=$fileId; offset=$position; byte diterima=${chunk.size}; ukuran total=$totalLength")
        }
        chunkPosition = 0
        chunkLength = chunk.size
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

    override fun close() {
        // Media3 may close from another thread while TDLib is waiting for a byte range.
        // Interrupt only this DataSource's active read; never cancel the shared TDLib file.
        var releaseNow = false
        val readingThread = synchronized(readLifecycleLock) {
            closed = true
            activeReadThread.also {
                if (it == null && streamLeaseHeld) {
                    streamLeaseHeld = false
                    releaseNow = true
                }
            }
        }
        // Interrupt outside the lock. The lease remains held until loadNextChunk's
        // finally block confirms that the TDLib range read has actually exited.
        readingThread?.interrupt()
        currentUri = null
        fileId = 0
        position = 0L
        bytesRemaining = 0L
        totalLength = C.LENGTH_UNSET.toLong()
        chunk = ByteArray(0)
        chunkPosition = 0
        chunkLength = 0
        if (releaseNow) endStreamLease()
    }

    internal class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = TelegramTdlibDataSource(
            identityResolver = { chatId, messageId, fileId ->
                TelegramClientManager.resolvePlaybackFileIdBlocking(chatId, messageId, fileId)
            }
        )
    }

    companion object {
        private const val CHUNK_BYTES = 512 * 1024
        @UnstableApi
        fun cacheIdentity(rawUrl: String): String? {
            val uri = runCatching { java.net.URI(rawUrl) }.getOrNull() ?: return null
            if (!uri.scheme.equals("telegram", ignoreCase = true) || uri.host != "media") return null
            val parts = uri.rawPath.orEmpty().split('/').filter(String::isNotBlank)
            val chatId = parts.getOrNull(0)?.toLongOrNull()
            val messageId = parts.getOrNull(1)?.toLongOrNull()
            val fileId = parts.getOrNull(2)?.substringBefore('.')?.toIntOrNull()
            if (parts.size != 3 || chatId == null || messageId == null || messageId <= 0L || fileId == null || fileId <= 0) return null
            return "telegram:$chatId:$messageId:$fileId"
        }
    }
}
