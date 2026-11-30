package com.example.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/** Observes the outer Media3 cache boundary for Telegram without changing reads. */
@UnstableApi
internal class TelegramCacheDiagnosticDataSource(
    private val delegate: DataSource
) : DataSource {
    private var openedSpec: DataSpec? = null
    private var readPosition = 0L
    private var bytesRead = 0L
    private var successfulReads = 0
    private var opened = false

    override fun addTransferListener(transferListener: TransferListener) =
        delegate.addTransferListener(transferListener)

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        openedSpec = dataSpec
        readPosition = dataSpec.position
        bytesRead = 0L
        successfulReads = 0
        opened = true
        TelegramPlaybackDiagnostics.record(
            "CacheDataSource dibuka",
            "uri=${safeUri(dataSpec.uri)}; posisi=${dataSpec.position}; posisiAbsolut=${dataSpec.absoluteStreamPosition}; offsetUri=${dataSpec.uriPositionOffset}; panjang=${dataSpec.length}; flags=${dataSpec.flags}; key=${dataSpec.key.orEmpty()}"
        )
        return try {
            val resolvedLength = delegate.open(dataSpec)
            TelegramPlaybackDiagnostics.record(
                "CacheDataSource open berhasil",
                "posisi=${dataSpec.position}; posisiAbsolut=${dataSpec.absoluteStreamPosition}; offsetUri=${dataSpec.uriPositionOffset}; panjang diminta=${dataSpec.length}; panjang hasil=$resolvedLength; uri=${safeUri(dataSpec.uri)}"
            )
            resolvedLength
        } catch (error: Throwable) {
            recordFailure("open", error)
            throw error
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
        val count = delegate.read(buffer, offset, length)
        if (count > 0) {
            readPosition += count
            bytesRead += count
            successfulReads++
            if (successfulReads <= 3) {
                TelegramPlaybackDiagnostics.record(
                    "CacheDataSource read berhasil",
                    "posisi awal baca=${readPosition - count}; diminta=$length; diterima=$count; posisi berikut=$readPosition; total diterima=$bytesRead"
                )
            }
        } else if (count == -1) {
            TelegramPlaybackDiagnostics.record(
                "CacheDataSource EOF",
                "posisi=$readPosition; total diterima=$bytesRead; jumlah read=$successfulReads"
            )
        }
        count
    } catch (error: Throwable) {
        if (isReadCancellation(error)) {
            TelegramPlaybackDiagnostics.record(
                "CacheDataSource read dibatalkan",
                "posisi=$readPosition; byte diterima=$bytesRead; jumlah read=$successfulReads; pembatalan saat sumber ditutup"
            )
        } else {
            recordFailure("read", error)
        }
        throw error
    }

    override fun getUri(): Uri? = delegate.uri
    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    override fun close() {
        try {
            delegate.close()
        } catch (error: Throwable) {
            recordFailure("close", error)
            throw error
        } finally {
            if (opened) TelegramPlaybackDiagnostics.record(
                "CacheDataSource ditutup",
                "posisi akhir=$readPosition; total diterima=$bytesRead; jumlah read=$successfulReads"
            )
            opened = false
            openedSpec = null
        }
    }

    private fun isReadCancellation(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any {
            it is InterruptedException || it is java.io.InterruptedIOException
        }

    private fun recordFailure(stage: String, error: Throwable) {
        val spec = openedSpec
        val chain = generateSequence(error) { it.cause }.take(8).mapIndexed { index, cause ->
            val reason = runCatching {
                cause.javaClass.methods.firstOrNull {
                    it.name == "getReason" && it.parameterCount == 0
                }?.invoke(cause)
            }.getOrNull()
            val reasonText = reason?.let { "; reason=$it" }.orEmpty()
            "#$index ${cause.javaClass.name}: ${cause.message.orEmpty()}$reasonText"
        }.joinToString(" -> ")
        TelegramPlaybackDiagnostics.record(
            "CacheDataSource gagal saat $stage",
            "posisi DataSpec=${spec?.position}; posisi absolut=${spec?.absoluteStreamPosition}; offset URI=${spec?.uriPositionOffset}; panjang DataSpec=${spec?.length}; flags=${spec?.flags}; posisi baca aktual=$readPosition; byte diterima=$bytesRead; jumlah read=$successfulReads; uri=${spec?.uri?.let(::safeUri)}; rantai=$chain"
        )
        android.util.Log.e("NSiO.TelegramCache", "CacheDataSource $stage failed at readPosition=$readPosition bytesRead=$bytesRead", error)
    }

    private fun safeUri(uri: Uri): String =
        "${uri.scheme}://${uri.host}${uri.encodedPath.orEmpty()}"
}
