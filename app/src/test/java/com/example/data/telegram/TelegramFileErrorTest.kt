package com.example.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramFileErrorTest {
    @Test
    fun classifiesFileIdentityAndReferenceErrors() {
        assertEquals(TelegramFileErrorKind.FILE_ID_INVALID, classifyTelegramFileError(400, "FILE_ID_INVALID").kind)
        assertEquals(TelegramFileErrorKind.FILE_REFERENCE_EXPIRED, classifyTelegramFileError(400, "FILE_REFERENCE_EXPIRED").kind)
        assertEquals(TelegramFileErrorKind.FILE_REFERENCE_INVALID, classifyTelegramFileError(400, "FILE_REFERENCE_INVALID").kind)
        assertEquals(TelegramFileErrorKind.FILE_REFERENCE_EMPTY, classifyTelegramFileError(400, "FILE_REFERENCE_EMPTY").kind)
    }

    @Test
    fun classifiesRangeAccessAndFloodErrors() {
        assertEquals(TelegramFileErrorKind.OFFSET_INVALID, classifyTelegramFileError(400, "OFFSET_INVALID").kind)
        assertEquals(TelegramFileErrorKind.LIMIT_INVALID, classifyTelegramFileError(400, "LIMIT_INVALID").kind)
        assertEquals(TelegramFileErrorKind.CHANNEL_PRIVATE, classifyTelegramFileError(400, "CHANNEL_PRIVATE").kind)
        val flood = classifyTelegramFileError(420, "FLOOD_WAIT_37")
        assertEquals(TelegramFileErrorKind.FLOOD_WAIT, flood.kind)
        assertEquals(37L, flood.retryAfterSeconds)
    }

    @Test
    fun parsesRetryAfterTextAndDoesNotInventWaitDuration() {
        assertEquals(12L, classifyTelegramFileError(420, "Too many requests: retry after 12").retryAfterSeconds)
        assertNull(classifyTelegramFileError(420, "Too many requests").retryAfterSeconds)
    }

    @Test
    fun exposesActionableMessagesWithoutTreatingUnknownErrorsAsKnownOnes() {
        assertEquals(
            TelegramFileErrorKind.OTHER,
            classifyTelegramFileError(500, "unexpected TDLib response").kind
        )
        assertEquals(
            true,
            describeTelegramFileError(400, "FILE_REFERENCE_EXPIRED").contains("pesan asal", ignoreCase = true)
        )
    }
}
