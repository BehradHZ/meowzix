package dev.behradhz.meowzix.data.telegram

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TelegramPlayablePreviewTest {
    @Test fun fastAudioReadPublishesBeforeSlowHistoryAndDeduplicatesMessages() = runTest {
        val history = CompletableDeferred<List<Long>>()
        val published = mutableListOf<List<Long>>()
        val job = async {
            collectTelegramPlayablePreview(
                reads = listOf({ history.await() }, { listOf(7L, 6L, 5L) }),
                key = { it },
            ) { published += it }
        }
        runCurrent()
        assertEquals(listOf(listOf(7L), listOf(6L, 5L)), published)
        assertFalse(job.isCompleted)
        history.complete(listOf(7L, 4L, 4L))
        job.await()
        assertEquals(listOf(listOf(7L), listOf(6L, 5L), listOf(4L)), published)
    }

    @Test fun firstSongIsCommittedSeparatelyAndLaterBatchesAreBounded() = runTest {
        val published = mutableListOf<List<Long>>()
        collectTelegramPlayablePreview(
            reads = listOf({ (1L..20L).toList() }),
            key = { it },
        ) { published += it }
        assertEquals(listOf(1, 8, 8, 3), published.map { it.size })
        assertEquals((1L..20L).toList(), published.flatten())
    }

    @Test fun emptyReadDoesNotPreventOtherReadFromPublishing() = runTest {
        val published = mutableListOf<Long>()
        collectTelegramPlayablePreview(
            reads = listOf({ emptyList<Long>() }, { listOf(42L) }),
            key = { it },
        ) { published += it }
        assertEquals(listOf(42L), published)
    }
}
