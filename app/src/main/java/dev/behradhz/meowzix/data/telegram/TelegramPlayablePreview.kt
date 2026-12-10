package dev.behradhz.meowzix.data.telegram

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Merge independent preview reads as they finish; one slow query cannot block the
 * first playable item. Serialize writes and deduplicate message IDs across reads.
 * Each read owns its network deadline; the caller owns persistence and session checks.
 */
internal suspend fun <T> collectTelegramPlayablePreview(
    reads: List<suspend () -> List<T>>,
    key: (T) -> Long,
    publish: suspend (List<T>) -> Unit,
) = coroutineScope {
    val mutex = Mutex()
    val seen = mutableSetOf<Long>()
    for (read in reads) {
        launch {
            val rows = read()
            mutex.withLock {
                val fresh = rows.filter { seen.add(key(it)) }
                if (fresh.isNotEmpty()) {
                    // Commit the first item immediately, then amortize playlist updates.
                    publish(fresh.take(1))
                    fresh.drop(1).chunked(8).forEach { publish(it) }
                }
            }
        }
    }
    Unit
}
