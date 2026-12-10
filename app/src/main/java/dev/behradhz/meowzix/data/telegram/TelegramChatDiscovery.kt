package dev.behradhz.meowzix.data.telegram

import dev.behradhz.meowzix.domain.telegram.TelegramChatSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi

/** A timed-out read is not an authoritative empty result. Never swallow caller cancellation. */
internal suspend fun <T> boundedChatRead(timeoutMs: Long = 1_000L, read: suspend () -> T): T? =
    withTimeoutOrNull(timeoutMs) {
        try {
            read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

internal fun mergeDiscoveredChatSummaries(
    cached: List<TelegramChatSummary>,
    incoming: List<TelegramChatSummary>,
    selectedIds: Set<Long>,
): List<TelegramChatSummary> {
    val result = LinkedHashMap<Long, TelegramChatSummary>()
    cached.forEach { result[it.chatId] = it.copy(selected = it.chatId in selectedIds) }
    incoming.forEach { item ->
        val previous = result[item.chatId]
        result[item.chatId] = item.copy(
            selected = item.chatId in selectedIds,
            profilePhotoRef = item.profilePhotoRef ?: previous?.profilePhotoRef,
        )
    }
    return result.values.toList()
}

/** One bounded, account-bound discovery path shared by Source Picker and Forward. */
internal suspend fun discoverTelegramChats(
    client: TdLibClientAdapter,
    query: String,
    limit: Int,
    onBatch: suspend (List<TdApi.Chat>) -> Unit,
): Boolean {
    val term = query.trim()
    val cap = limit.coerceIn(1, 50)
    if (term.isEmpty()) return true
    val resolved = linkedSetOf<Long>()
    var complete = true

    suspend fun publishIds(ids: List<Long>) {
        val missing = ids.distinct().filterNot(resolved::contains).take(cap - resolved.size)
        for (batch in missing.chunked(12)) {
            val rows = coroutineScope {
                batch.map { id -> async { boundedChatRead(600L) { client.sendBound(TdApi.GetChat(id)) } } }.awaitAll()
            }
            if (rows.any { it == null }) complete = false
            val chats = rows.filterNotNull().filterNot { isMtprotoProxySponsoredForwardChat(it.positions) }
            resolved.addAll(chats.map { it.id })
            if (chats.isNotEmpty()) onBatch(chats)
        }
    }

    val local = boundedChatRead(900L) { client.sendBound(TdApi.SearchChats(term, null, cap)) }
    if (local == null) complete = false
    publishIds(local?.chatIds?.toList().orEmpty())

    // Search on the server even when local results exist. A partially cached list is not exhaustive.
    // Avoid network work for ordinary one/two-letter queries.
    if (term.length >= 3 && resolved.size < cap) {
        val remote = coroutineScope {
            val server = async {
                boundedChatRead(2_000L) { client.sendBound(TdApi.SearchChatsOnServer(term, null, cap)) }
            }
            val public = async {
                boundedChatRead(2_000L) { client.sendBound(TdApi.SearchPublicChats(term.removePrefix("@"), null)) }
            }
            Pair(server.await(), public.await())
        }
        if (remote.first == null || remote.second == null) complete = false
        publishIds(remote.first?.chatIds?.toList().orEmpty() + remote.second?.chatIds?.toList().orEmpty())
    }

    if (term.startsWith("@") && term.length > 1) {
        val exact = boundedChatRead(1_000L) { client.sendBound(TdApi.SearchPublicChat(term.removePrefix("@"))) }
        if (exact != null && resolved.add(exact.id) && !isMtprotoProxySponsoredForwardChat(exact.positions)) {
            onBatch(listOf(exact))
        }
    }
    term.toLongOrNull()?.let { numericId ->
        publishIds(listOf(numericId))
    }
    return complete
}
