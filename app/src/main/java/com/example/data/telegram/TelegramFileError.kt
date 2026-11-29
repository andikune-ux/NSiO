package com.example.data.telegram

import java.util.Locale

internal enum class TelegramFileErrorKind {
    FILE_ID_INVALID,
    FILE_REFERENCE_EXPIRED,
    FILE_REFERENCE_INVALID,
    FILE_REFERENCE_EMPTY,
    OFFSET_INVALID,
    LIMIT_INVALID,
    CHANNEL_PRIVATE,
    FLOOD_WAIT,
    OTHER
}

internal data class TelegramFileError(
    val kind: TelegramFileErrorKind,
    val userMessage: String,
    val retryAfterSeconds: Long? = null
)

/**
 * Converts TDLib file-transfer errors into actionable diagnostics.
 * This deliberately does not retry protocol errors: callers must refresh the exact
 * message identity or correct the range before issuing another request.
 */
internal fun classifyTelegramFileError(code: Int, message: String): TelegramFileError {
    val normalized = message.uppercase(Locale.ROOT)
    val floodWait = Regex("""FLOOD_WAIT_(\\d+)""").find(normalized)?.groupValues?.getOrNull(1)?.toLongOrNull()
        ?: Regex("""RETRY AFTER\\s+(\\d+)""").find(normalized)?.groupValues?.getOrNull(1)?.toLongOrNull()
    val kind = when {
        "FILE_ID_INVALID" in normalized -> TelegramFileErrorKind.FILE_ID_INVALID
        "FILE_REFERENCE_EXPIRED" in normalized -> TelegramFileErrorKind.FILE_REFERENCE_EXPIRED
        "FILE_REFERENCE_INVALID" in normalized -> TelegramFileErrorKind.FILE_REFERENCE_INVALID
        "FILE_REFERENCE_EMPTY" in normalized -> TelegramFileErrorKind.FILE_REFERENCE_EMPTY
        "OFFSET_INVALID" in normalized -> TelegramFileErrorKind.OFFSET_INVALID
        "LIMIT_INVALID" in normalized -> TelegramFileErrorKind.LIMIT_INVALID
        "CHANNEL_PRIVATE" in normalized -> TelegramFileErrorKind.CHANNEL_PRIVATE
        "FLOOD_WAIT" in normalized || code == 420 -> TelegramFileErrorKind.FLOOD_WAIT
        else -> TelegramFileErrorKind.OTHER
    }
    val seconds = floodWait?.coerceAtLeast(1L)
    val detail = message.trim().take(180)
    val userMessage = when (kind) {
        TelegramFileErrorKind.FILE_ID_INVALID ->
            "Telegram menolak ID file. NSiO perlu memeriksa ulang file dari pesan asal yang tepat."
        TelegramFileErrorKind.FILE_REFERENCE_EXPIRED ->
            "Referensi file Telegram kedaluwarsa. Pulihkan metadata dari pesan asal, lalu coba putar kembali."
        TelegramFileErrorKind.FILE_REFERENCE_INVALID,
        TelegramFileErrorKind.FILE_REFERENCE_EMPTY ->
            "Referensi file Telegram tidak valid atau kosong. Metadata pesan asal perlu diperbarui."
        TelegramFileErrorKind.OFFSET_INVALID ->
            "Telegram menolak posisi pembacaan byte. Permintaan rentang video perlu diperiksa; permintaan identik tidak akan diulang."
        TelegramFileErrorKind.LIMIT_INVALID ->
            "Telegram menolak ukuran rentang byte. Ukuran permintaan video perlu diperbaiki."
        TelegramFileErrorKind.CHANNEL_PRIVATE ->
            "Akun Telegram tidak memiliki akses ke channel sumber. Periksa keanggotaan dan izin akun."
        TelegramFileErrorKind.FLOOD_WAIT ->
            if (seconds != null) "Telegram membatasi permintaan sementara. Tunggu sekitar $seconds detik sebelum mencoba lagi."
            else "Telegram membatasi permintaan sementara. Tunggu sebelum mencoba lagi agar pembatasan tidak bertambah."
        TelegramFileErrorKind.OTHER ->
            "TDLib gagal mengambil data video (kode $code)."
    }
    return TelegramFileError(kind, if (detail.isBlank()) userMessage else "$userMessage Detail TDLib: $detail", seconds)
}

internal fun describeTelegramFileError(code: Int, message: String): String =
    classifyTelegramFileError(code, message).let { failure ->
        val detail = message.trim().take(180)
        if (detail.isBlank()) failure.userMessage else "${failure.userMessage} (TDLib $code: $detail)"
    }
