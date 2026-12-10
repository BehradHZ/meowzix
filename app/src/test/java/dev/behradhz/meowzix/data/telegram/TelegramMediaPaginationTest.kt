package dev.behradhz.meowzix.data.telegram

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramMediaPaginationTest {
    private val audio = TelegramMediaFilter.AUDIO
    private val document = TelegramMediaFilter.DOCUMENT
    private val pages = mapOf(
        (audio to 0L) to TelegramMediaPage(listOf(100L, 90L), 80L),
        (document to 0L) to TelegramMediaPage(emptyList<Long>(), 85L),
        (audio to 80L) to TelegramMediaPage(listOf(80L, 60L), 0L),
        (document to 85L) to TelegramMediaPage(listOf(85L, 50L), 0L),
    )

    @Test fun independentCursorsContinueAcrossShortAndEmptyPages() = runTest {
        val requests = mutableListOf<Pair<TelegramMediaFilter, Long>>()
        val published = mutableListOf<Long>()
        scanTelegramMediaPages(null, { it }, { filter, cursor ->
            requests += filter to cursor
            pages.getValue(filter to cursor)
        }) { published += it }
        assertEquals(listOf(audio to 0L, document to 0L, audio to 80L, document to 85L), requests)
        assertEquals(listOf(100L, 90L, 80L, 60L, 85L, 50L), published)
    }

    @Test fun checkpointStopsEachFilterIndependently() = runTest {
        val requests = mutableListOf<Pair<TelegramMediaFilter, Long>>()
        val published = mutableListOf<Long>()
        scanTelegramMediaPages(80L, { it }, { filter, cursor ->
            requests += filter to cursor
            pages.getValue(filter to cursor)
        }) { published += it }
        assertEquals(listOf(audio to 0L, document to 0L, document to 85L), requests)
        assertEquals(listOf(100L, 90L, 85L), published)
    }

    @Test fun repeatedCursorFailsInsteadOfReportingCompletion() = runTest {
        val result = runCatching {
            scanTelegramMediaPages(null, { it }, { filter, _ ->
                if (filter == audio) TelegramMediaPage(listOf(100L), 100L)
                else TelegramMediaPage(emptyList<Long>(), 0L)
            }) {}
        }
        assertTrue(result.exceptionOrNull() is TelegramMediaPaginationException)
    }

    @Test fun invalidOrderCannotAdvanceCheckpoint() = runTest {
        val published = mutableListOf<Long>()
        val result = runCatching {
            scanTelegramMediaPages(null, { it }, { _, _ ->
                TelegramMediaPage(listOf(3L, 5L), 0L)
            }) { published += it }
        }
        assertTrue(result.exceptionOrNull() is TelegramMediaPaginationException)
        assertTrue(published.isEmpty())
    }

    @Test fun failureOfEitherFilterDoesNotReportCompletion() = runTest {
        val published = mutableListOf<Long>()
        val result = runCatching {
            scanTelegramMediaPages(null, { it }, { filter, _ ->
                if (filter == document) error("network failed")
                TelegramMediaPage(listOf(5L), 0L)
            }) { published += it }
        }
        assertTrue(result.isFailure)
        assertEquals(listOf(5L), published)
    }

    @Test fun cancellationPropagates() = runTest {
        val result = runCatching {
            scanTelegramMediaPages<Long>(null, { it }, { _, _ ->
                throw CancellationException("cancel")
            }) {}
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }
}
