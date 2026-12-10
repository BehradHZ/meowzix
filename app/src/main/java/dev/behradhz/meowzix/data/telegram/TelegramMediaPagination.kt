package dev.behradhz.meowzix.data.telegram

internal enum class TelegramMediaFilter { AUDIO, DOCUMENT }

internal data class TelegramMediaPage<T>(val rows: List<T>, val nextCursor: Long)

internal class TelegramMediaPaginationException : IllegalStateException("Telegram media pagination did not progress")

/** Each filter has its own cursor. Short/empty pages are not exhaustion when TDLib supplies a next cursor. */
internal suspend fun <T> scanTelegramMediaPages(
    checkpoint: Long?,
    key: (T) -> Long,
    read: suspend (TelegramMediaFilter, Long) -> TelegramMediaPage<T>,
    publish: suspend (List<T>) -> Unit,
) {
    val cursors = TelegramMediaFilter.entries.associateWith { 0L }.toMutableMap()
    while (cursors.isNotEmpty()) {
        for (filter in TelegramMediaFilter.entries) {
            val cursor = cursors[filter] ?: continue
            val page = read(filter, cursor)
            val ids = page.rows.map(key)
            if (ids.any { it <= 0L || (cursor != 0L && it > cursor) } ||
                ids.zipWithNext().any { (a, b) -> a < b } ||
                page.nextCursor < 0L ||
                (page.nextCursor != 0L && cursor != 0L && page.nextCursor >= cursor)
            ) throw TelegramMediaPaginationException()
            val fresh = page.rows.filter { checkpoint == null || key(it) > checkpoint }
            if (fresh.isNotEmpty()) publish(fresh)
            if (page.nextCursor == 0L || (checkpoint != null &&
                    (ids.any { it <= checkpoint } || page.nextCursor <= checkpoint))) {
                cursors.remove(filter)
            } else {
                cursors[filter] = page.nextCursor
            }
        }
    }
}
