package com.example.data.telegram

/**
 * Classifies a TDLib history page without treating a short page as end-of-history.
 * A repeated page that contains no message older than the cursor is a failed scan,
 * not a successful backfill. The caller handles the known-newest boundary after
 * processing the usable messages in the current page.
 */
internal enum class TelegramHistoryPageAction {
    COMPLETE,
    CONTINUE,
    STALLED
}

internal fun telegramHistoryPageAction(
    returnedMessageCount: Int,
    usableMessageCount: Int
): TelegramHistoryPageAction = when {
    returnedMessageCount <= 0 -> TelegramHistoryPageAction.COMPLETE
    usableMessageCount <= 0 -> TelegramHistoryPageAction.STALLED
    else -> TelegramHistoryPageAction.CONTINUE
}
