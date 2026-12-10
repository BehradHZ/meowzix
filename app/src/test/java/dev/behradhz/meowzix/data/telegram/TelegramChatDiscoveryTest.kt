package dev.behradhz.meowzix.data.telegram

import dev.behradhz.meowzix.domain.telegram.TelegramChatKind
import dev.behradhz.meowzix.domain.telegram.TelegramChatSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TelegramChatDiscoveryTest {
    @Test fun cachedRowsRemainVisibleAndIncomingMetadataIsDeduplicated() {
        val cached = TelegramChatSummary(1, "Old", TelegramChatKind.PRIVATE, false, "file://avatar")
        val incoming = TelegramChatSummary(1, "New", TelegramChatKind.PRIVATE, false)
        val archived = TelegramChatSummary(2, "Archived", TelegramChatKind.PRIVATE, false, isArchived = true)
        val result = mergeDiscoveredChatSummaries(listOf(cached, archived), listOf(incoming), setOf(1))
        assertEquals(listOf(1L, 2L), result.map { it.chatId })
        assertEquals("New", result.first().title)
        assertEquals("file://avatar", result.first().profilePhotoRef)
        assertTrue(result.first().selected)
        assertTrue(result.last().isArchived)
    }

    @Test fun timeoutAndCancellationAreNotAuthoritativeEmptyResults() = runTest {
        assertNull(boundedChatRead(10L) { delay(100L); listOf(1L) })
        assertEquals(emptyList<Long>(), boundedChatRead(10L) { emptyList<Long>() })
        try {
            boundedChatRead(10L) { throw CancellationException("superseded search") }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
    }
}
